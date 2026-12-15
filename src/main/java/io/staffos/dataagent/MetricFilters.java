package io.staffos.dataagent;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import io.staffos.dataagent.RowFilters.Group;
import io.staffos.dataagent.RowFilters.Mode;
import io.staffos.dataagent.RowFilters.Op;
import io.staffos.dataagent.RowFilters.Rule;
import io.staffos.dataagent.RowFilters.Term;
import io.staffos.dataagent.Semantics.Spec;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;
import io.staffos.dataagent.Warehouse.Table;

/** 原子指标内的三层组合筛选。列从已授权模型解析，运算符固定，所有值只通过参数绑定。 */
final class MetricFilters {
	record Conditions(Mode mode, List<Rule> blocks) {}
	private static final Set<String> RESERVED = Set.of("tenant_id","batch_id");
	private static final Set<String> SCOPED = Set.of("region","channel");
	private static final Set<Op> RANGE_OPS = Set.of(Op.EQ,Op.NE,Op.IN,Op.NOT_IN,Op.IS_NULL,Op.NOT_NULL);

	private static Conditions conditions(Spec spec) {
		if (spec.conditions()!=null || spec.filter()==null) return spec.conditions();
		var term = new Term(spec.filter(),Op.EQ,List.of(spec.equalsValue()));
		return new Conditions(Mode.ALL,List.of(new Rule(Mode.ALL,List.of(new Group(Mode.ALL,List.of(term))))));
	}

	static Set<String> keys(Spec spec) {
		if (spec.conditions()==null) return spec.filter()==null ? Set.of() : Set.of(spec.filter());
		var keys = new LinkedHashSet<String>();
		for (var block : spec.conditions().blocks())
			for (var group : block.groups())
				for (var term : group.terms()) keys.add(term.key());
		return keys;
	}

	static void validate(Actor actor, Spec spec, List<Field> fields) {
		if (spec.conditions()==null) return;
		if (spec.op().composite() || spec.filter()!=null || spec.equalsValue()!=null) throw SalesPlan.invalid();
		var rule = spec.conditions();
		if (rule.mode()==null || rule.blocks()==null || rule.blocks().isEmpty() || rule.blocks().size()>4) throw SalesPlan.invalid();
		var allowed = fields.stream().collect(Collectors.toMap(Field::key,Function.identity()));
		int terms = 0, values = 0;
		for (var block : rule.blocks()) {
			if (block==null || block.mode()==null || block.groups()==null || block.groups().isEmpty() || block.groups().size()>4)
				throw SalesPlan.invalid();
			for (var group : block.groups()) {
				if (group==null || group.mode()==null || group.terms()==null || group.terms().isEmpty() || group.terms().size()>6)
					throw SalesPlan.invalid();
				for (var t : group.terms()) {
					if (t==null || t.key()==null || t.op()==null || t.values()==null || RESERVED.contains(t.key())
						|| !allowed.containsKey(t.key()) || ++terms>24 || (values += t.values().size())>96
						|| SCOPED.contains(t.key()) && !RANGE_OPS.contains(t.op())) throw SalesPlan.invalid();
					RowFilters.constants(t,allowed.get(t.key()));
				}
			}
		}
		if (!permitted(actor,spec)) throw SalesScope.denied();
	}

	static boolean permitted(Actor actor, Spec spec) {
		return permitted(actor.scope(),spec);
	}

	static boolean permitted(SalesScope range, Spec spec) {
		if (spec.conditions()==null) {
			if (spec.filter()==null || !SCOPED.contains(spec.filter())) return true;
			return scope(range,spec.filter()).contains(spec.equalsValue());
		}
		for (var block : spec.conditions().blocks())
			for (var group : block.groups())
				for (var t : group.terms())
					if (SCOPED.contains(t.key()) && !scope(range,t.key()).containsAll(t.values())) return false;
		return true;
	}

	private static List<String> scope(SalesScope range, String key) {
		return "region".equals(key) ? range.visibleRegions() : range.visibleChannels();
	}

	// 预汇总表只保留维度、日期与度量的合计。逐行数值和标识筛选必须使用物化明细。
	static boolean canUseSums(Spec spec, List<Field> columns) {
		if (spec.op().composite()) return true;
		if (spec.op()!=Semantics.Op.SUM) return false;
		var keys = keys(spec);
		return keys.isEmpty() || columns.stream()
			.filter(f -> f.role()==Role.DIMENSION || f.role()==Role.TIME)
			.map(Field::key).collect(Collectors.toSet()).containsAll(keys);
	}

	static String sql(Spec spec, Table table, Map<String,Field> columns, Map<String,Object> args, int index) {
		// 兼容老版单列等值条件，包括已发布时未具备类型信息的字段。
		if (spec.conditions()==null) {
			if (spec.filter()==null) return "";
			String param = "cond" + index;
			args.put(param,spec.equalsValue());
			return table.quote(spec.filter()) + "=:" + param;
		}
		var blocks = new ArrayList<String>();
		int n = 0;
		for (var rule : spec.conditions().blocks()) {
			var groups = new ArrayList<String>();
			for (var group : rule.groups()) {
				var terms = new ArrayList<String>();
				for (var t : group.terms()) {
					var field = columns.get(t.key());
					if (field==null || RESERVED.contains(t.key())) throw SalesScope.denied();
					terms.add(term(table,field,t,args,"mc"+index+"t"+(n++)+"v"));
				}
				groups.add(join(group.mode(),terms));
			}
			blocks.add(join(rule.mode(),groups));
		}
		return join(spec.conditions().mode(),blocks);
	}

	private static String join(Mode mode, List<String> clauses) {
		if (clauses.isEmpty()) throw SalesPlan.invalid();
		return "(" + String.join(mode==Mode.ALL ? " AND " : " OR ",clauses) + ")";
	}

	private static String term(Table table, Field field, Term term, Map<String,Object> args, String prefix) {
		var column = table.quote(field.key());
		var names = new ArrayList<String>();
		for (var value : RowFilters.constants(term,field)) {
			String name = prefix + names.size();
			Object param = value;
			if (value instanceof LocalDate day) param = new org.springframework.jdbc.core.SqlParameterValue(
				java.sql.Types.DATE, java.sql.Date.valueOf(day));
			else if (table.engine()==Warehouse.Engine.HIVE && value instanceof BigDecimal n)
				param = new org.springframework.jdbc.core.SqlParameterValue(java.sql.Types.DECIMAL,n);
			args.put(name,param);
			names.add(":" + name);
		}
		return switch (term.op()) {
			case EQ -> column + "=" + names.get(0);
			case NE -> column + "<>" + names.get(0);
			case GT -> column + ">" + names.get(0);
			case GE -> column + ">=" + names.get(0);
			case LT -> column + "<" + names.get(0);
			case LE -> column + "<=" + names.get(0);
			case IN, NOT_IN -> column + (term.op()==Op.IN ? " IN (" : " NOT IN (") + String.join(",",names) + ")";
			case BETWEEN -> column + " BETWEEN " + names.get(0) + " AND " + names.get(1);
			case IS_NULL -> column + " IS NULL";
			case NOT_NULL -> column + " IS NOT NULL";
			case CONTAINS, STARTS -> {
				// 使用字面量位置函数，百分号和下划线不会被当成匹配符。
				var value = names.get(0);
				String position = switch (table.engine()) {
					case MYSQL, HIVE -> "LOCATE(" + value + "," + column + ")";
					case CLICKHOUSE -> "position(" + column + "," + value + ")";
					default -> "POSITION(" + value + " IN " + column + ")";
				};
				yield position + (term.op()==Op.STARTS ? "=1" : ">0");
			}
		};
	}

	// 发布判重按逻辑结构与有类型的常量比较。去重、展开同类关系，不交换不同逻辑层次。
	private sealed interface Expression permits Leaf, Junction {}
	private record Leaf(String key, Op op, List<String> values) implements Expression {}
	private record Junction(Mode mode, Set<Expression> children) implements Expression {}

	private static Expression junction(Mode mode, List<Expression> children) {
		var parts = new HashSet<Expression>();
		for (var child : children) {
			if (child instanceof Junction j && j.mode()==mode) parts.addAll(j.children());
			else parts.add(child);
		}
		return parts.size()==1 ? parts.iterator().next() : new Junction(mode,Set.copyOf(parts));
	}

	static boolean same(Spec a, Spec b, List<Field> fields) {
		if (a.conditions()==null && b.conditions()==null)
			return java.util.Objects.equals(a.filter(),b.filter()) && java.util.Objects.equals(a.equalsValue(),b.equalsValue());
		if (!keys(a).equals(keys(b))) return false;
		var numeric = fields.stream().filter(f -> "number".equals(Federation.family(f.type()))).map(Field::key).collect(Collectors.toSet());
		return java.util.Objects.equals(expression(a,numeric),expression(b,numeric));
	}

	private static Expression expression(Spec spec, Set<String> numeric) {
		var scope = conditions(spec);
		if (scope==null) return null;
		return junction(scope.mode(),scope.blocks().stream().map(r ->
			junction(r.mode(),r.groups().stream().map(g ->
				junction(g.mode(),g.terms().stream().map(t -> leaf(t,numeric)).toList())).toList())).toList());
	}

	private static Expression leaf(Term t, Set<String> numeric) {
		var op = t.op();
		var values = t.values();
		if (numeric.contains(t.key())) values = values.stream().map(v -> {
			try { return new BigDecimal(v).stripTrailingZeros().toString(); }
			catch (NumberFormatException e) { return v; }
		}).toList();
		if (op==Op.IN || op==Op.NOT_IN) {
			var test = op==Op.IN ? Op.EQ : Op.NE;
			return junction(op==Op.IN ? Mode.ANY : Mode.ALL, values.stream()
				.<Expression>map(v -> new Leaf(t.key(),test,List.of(v))).toList());
		}
		if (op==Op.BETWEEN) return junction(Mode.ALL,List.of(
			new Leaf(t.key(),Op.GE,List.of(values.get(0))),new Leaf(t.key(),Op.LE,List.of(values.get(1)))));
		return new Leaf(t.key(),op,values);
	}
}
