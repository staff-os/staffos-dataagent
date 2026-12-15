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

	record Pair(String leftKey, String rightKey) {}

	record Arm(String source, String view, String leftKey, String rightKey, Kind kind, Map<String,String> outputs,
		@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY) List<Pair> more,
		@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Integer parent) {
		Arm {
			more = more == null ? List.of() : more;
			if (more.size() > 3 || more.stream().anyMatch(java.util.Objects::isNull)) throw SalesPlan.invalid();
		}

		List<Pair> pairs() {
			var keys = new ArrayList<Pair>();
			keys.add(new Pair(leftKey, rightKey));
			keys.addAll(more);
			return keys;
		}

		int origin() { return parent == null ? 0 : parent; }
	}

	enum Kind {
		LEFT, INNER
	}

	record Relation(String view, String leftKey, String rightKey, Kind kind,
		@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String source,
		@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY) List<Arm> extra,
		@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY) List<Pair> more) {
		Relation {
			extra = extra == null ? List.of() : extra;
			more = more == null ? List.of() : more;
			if (extra.size() > 3 || !extra.isEmpty() && source == null || more.size() > 3
				|| more.stream().anyMatch(java.util.Objects::isNull)) throw SalesPlan.invalid();
			int index = 1;
			for (var arm : extra) {
				if (arm == null || arm.source() == null || arm.view() == null || arm.kind() == null || arm.leftKey() == null
					|| arm.rightKey() == null || arm.outputs() == null || arm.outputs().size() > 64
					|| arm.origin() < 0 || arm.origin() > index) throw SalesPlan.invalid();
				index++;
			}
		}

		Relation project(List<Field> fields) {
			var keys = fields.stream().map(Field::key).collect(Collectors.toSet());
			return new Relation(view, leftKey, rightKey, kind, source, extra.stream().map(a -> {
				var visible = new LinkedHashMap<>(a.outputs());
				visible.keySet().retainAll(keys);
				return new Arm(a.source(),a.view(),a.leftKey(),a.rightKey(),a.kind(),visible,a.more(),a.parent());
			}).toList(), more);
		}
	}

	static List<Arm> arms(Definition d) {
		var r = d.join();
		var list = new ArrayList<Arm>();
		list.add(new Arm(r.source(),r.view(),r.leftKey(),r.rightKey(),r.kind(),d.relatedFields(),r.more(),null));
		list.addAll(r.extra());
		return list;
	}

	List<Arm> arms() {
		return arms(definition);
	}

	Table side(int i) {
		return i == 0 ? related : others.get(i - 1);
	}

	record Summary(long mainRows, long emptyKeys, long unmatchedRows, long resultRows) {
	}

	Map<String, Field> available() {
		var axes = new ArrayList<Map<String,Field>>();
		axes.add(main.fields().stream().collect(Collectors.toMap(Field::key, Function.identity())));
		var output = new LinkedHashMap<>(axes.get(0));
		var physical = new LinkedHashMap<Table,Map<String,Field>>();
		physical.put(main,axes.get(0));
		var links = arms();
		for (int i = 0; i < links.size(); i++) {
			var arm = links.get(i);
			var right = physical.computeIfAbsent(side(i),t -> t.fields().stream().collect(Collectors.toMap(Field::key, Function.identity())));
			var left = axes.get(arm.origin());
			var usedLeft = new java.util.HashSet<String>();
			var usedRight = new java.util.HashSet<String>();
			for (var pair : arm.pairs()) {
				var l = left.get(pair.leftKey());
				var r = right.get(pair.rightKey());
				if (l == null || r == null || !usedLeft.add(l.key()) || !usedRight.add(r.key())) throw SalesPlan.invalid();
				if (i == 0 && definition.join().source() == null) {
					if (!l.type().equals(r.type())) throw SalesPlan.invalid();
				} else {
					String family = Federation.family(l.type());
					if (family.isEmpty() || !family.equals(Federation.family(r.type()))) throw SalesPlan.invalid();
				}
			}
			axes.add(right);
			if (arm.outputs().size() != arm.outputs().values().stream().distinct().count()) throw SalesPlan.invalid();
			for (var entry : arm.outputs().entrySet()) {
				main.quote(entry.getKey());
				var column = right.get(entry.getValue());
				if (!entry.getKey().startsWith(i == 0 ? "related_" : "dim_") || column == null
					|| output.putIfAbsent(entry.getKey(),column) != null) throw SalesPlan.invalid();
			}
		}
		return output;
	}

	void requireUnique(Map<String, Object> params, boolean scoped) {
		var links = arms();
		var checked = new java.util.HashSet<Map.Entry<Table,List<String>>>();
		for (int i = 0; i < links.size(); i++) {
			var related = side(i);
			var keys = links.get(i).pairs().stream().map(p -> related.quote(p.rightKey())).toList();
			if (!checked.add(Map.entry(related,keys))) continue;
			String sql = "SELECT 1 FROM " + related.name() + " WHERE "
				+ (scoped ? ScopedView.scope("") : "tenant_id=:tenant")
				+ " AND " + nonNull(keys) + " GROUP BY " + String.join(",",keys) + " HAVING COUNT(*)>1 LIMIT 1";
			if (!QueryControl.fetch(related.jdbc(), sql, params, (rs, index) -> 1).isEmpty())
				throw new ResponseStatusException(HttpStatusCode.valueOf(422), "同一租户的组合匹配键不唯一");
		}
	}

	private static String nonNull(List<String> keys) {
		return keys.stream().map(k -> k + " IS NOT NULL").collect(Collectors.joining(" AND "));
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
		String empty = arms().get(0).pairs().stream().map(p -> "m." + main.quote(p.leftKey()) + " IS NULL").collect(Collectors.joining(" OR "));
		String sql = "SELECT COUNT(*),COUNT(CASE WHEN " + empty + " THEN 1 END),"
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
		var pairs = arms().get(0).pairs();
		var keys = new ArrayList<String>();
		var on = new StringBuilder(" ON m.tenant_id=r.tenant_id");
		var columns = new ArrayList<>(List.of("tenant_id", "COUNT(*) AS model_match"));
		for (int i = 0; i < pairs.size(); i++) {
			var pair = pairs.get(i);
			String column = related.quote(pair.rightKey());
			keys.add(column);
			columns.add(column + " AS model_key_" + i);
			on.append(" AND m.").append(main.quote(pair.leftKey())).append("=r.model_key_").append(i);
		}
		aliases().forEach((alias, column) -> columns.add("MIN(" + related.quote(definition.relatedFields().get(alias)) + ") AS " + column));
		// 同一组合只允许匹配一次，防止主表金额随维表重复被放大。
		String right = "SELECT " + String.join(",", columns) + " FROM " + related.name()
			+ " WHERE " + ScopedView.scope("") + " AND " + nonNull(keys)
			+ " GROUP BY tenant_id," + String.join(",",keys) + " HAVING COUNT(*)=1";
		return " FROM " + main.name() + " m " + kind.name() + " JOIN (" + right + ") r" + on
			+ " WHERE " + ScopedView.scope("m.");
	}
}
