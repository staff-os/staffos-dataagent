package io.staffos.dataagent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatusCode;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Table;

record ModelJoin(Table main, Table related, Definition definition, List<Table> others) {
	ModelJoin(Table main, Table related, Definition definition) {
		this(main, related, definition, List.of());
	}

	record Arm(String source, String view, String leftKey, String rightKey, Kind kind, Map<String,String> outputs) {
	}

	enum Kind {
		LEFT, INNER
	}

	record Relation(String view, String leftKey, String rightKey, Kind kind,
		@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String source,
		@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY) List<Arm> extra) {
		Relation {
			extra = extra == null ? List.of() : extra;
			if (extra.size() > 3 || !extra.isEmpty() && source == null) throw SalesPlan.invalid();
			for (var arm : extra)
				if (arm == null || arm.source() == null || arm.view() == null || arm.kind() == null || arm.leftKey() == null
					|| arm.rightKey() == null || arm.outputs() == null || arm.outputs().size() > 64) throw SalesPlan.invalid();
		}

		Relation project(List<Field> fields) {
			var keys = fields.stream().map(Field::key).collect(Collectors.toSet());
			return new Relation(view, leftKey, rightKey, kind, source, extra.stream().map(a -> {
				var visible = new LinkedHashMap<>(a.outputs());
				visible.keySet().retainAll(keys);
				return new Arm(a.source(), a.view(), a.leftKey(), a.rightKey(), a.kind(), visible);
			}).toList());
		}
	}

	List<Arm> arms() {
		var r = definition.join();
		var list = new ArrayList<Arm>();
		list.add(new Arm(r.source(), r.view(), r.leftKey(), r.rightKey(), r.kind(), definition.relatedFields()));
		list.addAll(r.extra());
		return list;
	}

	Table side(int i) {
		return i == 0 ? related : others.get(i - 1);
	}

	record Summary(long mainRows, long emptyKeys, long unmatchedRows, long resultRows) {
	}

	Map<String, Field> available() {
		var left = main.fields().stream().collect(Collectors.toMap(Field::key, Function.identity(), (a, b) -> a, LinkedHashMap::new));
		var right = related.fields().stream().collect(Collectors.toMap(Field::key, Function.identity()));
		var relation = definition.join();
		var leftKey = left.get(relation.leftKey());
		var rightKey = right.get(relation.rightKey());
		if (leftKey == null || rightKey == null) throw SalesPlan.invalid();
		if (relation.source() == null) {
			if (!leftKey.type().equals(rightKey.type())) throw SalesPlan.invalid();
		} else {
			var family = Federation.family(leftKey.type());
			if (family.isEmpty() || !family.equals(Federation.family(rightKey.type()))) throw SalesPlan.invalid();
		}
		for (var entry : definition.relatedFields().entrySet()) {
			String alias = entry.getKey();
			Field column = right.get(entry.getValue());
			if (alias == null || !alias.startsWith("related_") || column == null || left.containsKey(alias)) throw SalesPlan.invalid();
			main.quote(alias);
			left.put(alias, column);
		}
		if (definition.relatedFields().size() != definition.relatedFields().values().stream().distinct().count()) throw SalesPlan.invalid();
		var physical = main.fields().stream().collect(Collectors.toMap(Field::key, Function.identity()));
		for (int i = 0; i < others.size(); i++) {
			var a = relation.extra().get(i);
			var schema = others.get(i).fields().stream().collect(Collectors.toMap(Field::key, Function.identity()));
			var l = physical.get(a.leftKey());
			var r = schema.get(a.rightKey());
			if (l == null || r == null || Federation.family(l.type()).isEmpty()
				|| !Federation.family(l.type()).equals(Federation.family(r.type()))) throw SalesPlan.invalid();
			for (var e : a.outputs().entrySet()) {
				main.quote(e.getKey());
				var field = schema.get(e.getValue());
				if (!e.getKey().startsWith("dim_") || field == null || left.putIfAbsent(e.getKey(), field) != null) throw SalesPlan.invalid();
			}
		}
		return left;
	}

	void requireUnique(Map<String, Object> params, boolean scoped) {
		var links = arms();
		for (int i = 0; i < links.size(); i++) checkUnique(side(i), links.get(i).rightKey(), params, scoped);
	}

	static void checkUnique(Table related, String rightKey, Map<String,Object> params, boolean scoped) {
		String key = related.quote(rightKey);
		String sql = "SELECT 1 FROM " + related.name() + " WHERE "
			+ (scoped ? ScopedView.scope("") : "tenant_id=:tenant")
			+ " AND " + key + " IS NOT NULL GROUP BY " + key + " HAVING COUNT(*)>1 LIMIT 1";
		if (!QueryControl.fetch(related.jdbc(), sql, params, (rs, index) -> 1).isEmpty())
			throw new ResponseStatusException(HttpStatusCode.valueOf(422), "关联视图中，同一租户的关联字段值重复");
	}

	Table table() {
		var columns = new ArrayList<>(List.of("m.tenant_id AS tenant_id", "m.region AS region", "m.channel AS channel"));
		var aliases = aliases();
		for (var field : definition.fields()) {
			String key = field.key();
			if (List.of("region", "channel").contains(key)) continue;
			String from = aliases.get(key);
			// ClickHouse 左关联的空侧默认可能用零值填充，因此使用匹配标记判断真实空值。
			String expression = from == null ? "m." + main.quote(key) : "CASE WHEN r.model_match=1 THEN r." + from + " END";
			columns.add(expression + " AS " + main.quote(key));
		}
		return new Table(main.jdbc(), "(SELECT " + String.join(",", columns) + from(definition.join().kind()) + ") model_rows", main.engine());
	}

	Summary summary(Map<String, Object> params) {
		String sql = "SELECT COUNT(*),COUNT(CASE WHEN m." + main.quote(definition.join().leftKey()) + " IS NULL THEN 1 END),"
			+ "COUNT(CASE WHEN r.model_match=1 THEN 1 END)" + from(Kind.LEFT);
		return main.jdbc().queryForObject(sql, params, (rs, index) -> {
			long rows = rs.getLong(1);
			long matched = rs.getLong(3);
			return new Summary(rows, rs.getLong(2), rows - matched, definition.join().kind() == Kind.LEFT ? rows : matched);
		});
	}

	private Map<String, String> aliases() {
		var aliases = new LinkedHashMap<String, String>();
		definition.relatedFields().keySet().stream().sorted().forEach(key -> aliases.put(key, "model_field_" + aliases.size()));
		return aliases;
	}

	private String from(Kind kind) {
		var relation = definition.join();
		String rightKey = related.quote(relation.rightKey());
		var columns = new ArrayList<>(List.of("tenant_id", rightKey + " AS model_key", "COUNT(*) AS model_match"));
		aliases().forEach((alias, column) -> columns.add("MIN(" + related.quote(definition.relatedFields().get(alias)) + ") AS " + column));
		// 每个匹配键最多产生一行。即使外部视图在独立查询之间发生变化，也不会放大主表金额。
		String right = "SELECT " + String.join(",", columns) + " FROM " + related.name()
			+ " WHERE " + ScopedView.scope("") + " AND " + rightKey + " IS NOT NULL"
			+ " GROUP BY tenant_id," + rightKey + " HAVING COUNT(*)=1";
		return " FROM " + main.name() + " m " + kind.name() + " JOIN (" + right + ") r"
			+ " ON m.tenant_id=r.tenant_id AND m." + main.quote(relation.leftKey()) + "=r.model_key"
			+ " WHERE " + ScopedView.scope("m.");
	}
}
