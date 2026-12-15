package io.staffos.dataagent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

import com.fasterxml.jackson.annotation.JsonInclude;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;

/** 只编译已声明的业务字段及常量。按定义顺序计算，不解释客户端表达式。 */
final class Calculations {
	enum Op { ADD, SUBTRACT, MULTIPLY, DIVIDE, YEAR, QUARTER, MONTH, CONCAT, CASE }
	@JsonInclude(JsonInclude.Include.NON_NULL)
	record Formula(String key, String name, Op op, String left, String right, String constant,
			RowFilters.Rule condition, String yes, String no) {
		Field output() {
			return switch (op) {
				case ADD, SUBTRACT, MULTIPLY, DIVIDE -> new Field(key, name, Role.MEASURE, "DECIMAL");
				default -> new Field(key, name, Role.DIMENSION, "VARCHAR");
			};
		}

		Set<String> inputs() {
			var keys = new LinkedHashSet<String>();
			if (left != null) keys.add(left);
			if (right != null) keys.add(right);
			if (condition != null) condition.groups().forEach(g -> g.terms().forEach(t -> keys.add(t.key())));
			return keys;
		}
	}

	// 展开多层依赖，供字段变更分析和来源视图追踪。重复引用同一列时只记一次。
	static Map<String,Set<String>> lineage(Definition d) {
		var sources = new HashMap<String,Set<String>>();
		for (var formula : formulas(d)) {
			var origin = new LinkedHashSet<String>();
			for (var key : formula.inputs()) origin.addAll(sources.getOrDefault(key, Set.of(key)));
			sources.put(formula.key(), origin);
		}
		return sources;
	}

	static List<Formula> formulas(Definition d) {
		return d.preparation() == null ? List.of() : d.preparation().calculations();
	}

	private final List<Function<Object[],Object>> functions = new ArrayList<>();
	private final long[] zeroDivisors;
	private final int start;

	static Calculations compile(Definition d, List<String> order) {
		return new Calculations(d, order);
	}

	private Calculations(Definition d, List<String> order) {
		var rules = formulas(d);
		int physical = d.fields().size() - rules.size();
		if (rules.size() > 8 || physical < 1 || order.size() < rules.size()) throw SalesPlan.invalid();
		this.start = order.size() - rules.size();
		this.zeroDivisors = new long[rules.size()];
		var available = new ArrayList<>(d.fields().subList(0, physical));
		for (int i = 0; i < rules.size(); i++) {
			var f = rules.get(i);
			if (f == null || f.key() == null || !f.key().matches("calc_[0-9a-f]{12}")
				|| !Datasets.label(f.name()) || f.op() == null || !f.key().equals(order.get(start + i))
				|| !f.output().equals(d.fields().get(physical + i))
				|| available.stream().anyMatch(a -> f.key().equalsIgnoreCase(a.key()) || f.name().equals(a.name())))
				throw SalesPlan.invalid();
			functions.add(compileOne(f, available, order, i));
			available.add(f.output());
		}
	}

	private static int position(List<Field> available, List<String> order, String key, String kind) {
		if (key == null || Preparation.SCOPE.contains(key) || !order.contains(key)
			|| available.stream().noneMatch(f -> key.equals(f.key()) && kind.equals(Federation.family(f.type()))))
			throw SalesPlan.invalid();
		return order.indexOf(key);
	}

	private Function<Object[],Object> compileOne(Formula f, List<Field> available, List<String> order, int index) {
		if (f.op() == Op.CASE) {
			if (f.condition() == null || f.left() != null || f.right() != null || f.constant() != null
				|| !Datasets.label(f.yes()) || !Datasets.label(f.no()) || f.yes().equals(f.no())) throw SalesPlan.invalid();
			var rule = RowFilters.compile(f.condition(), available, order);
			return row -> rule.keep(row) ? f.yes() : f.no();
		}
		if (f.condition() != null || f.yes() != null || f.no() != null) throw SalesPlan.invalid();
		return switch (f.op()) {
			case YEAR, MONTH, QUARTER -> {
				if (f.right() != null || f.constant() != null) throw SalesPlan.invalid();
				int left = position(available, order, f.left(), "date");
				yield row -> period(f.op(), row[left]);
			}
			case CONCAT -> {
				int left = position(available, order, f.left(), "text");
				int right = position(available, order, f.right(), "text");
				if (f.constant() == null || f.constant().length() > 16 || f.constant().chars().anyMatch(Character::isISOControl))
					throw SalesPlan.invalid();
				yield row -> join(row[left], row[right], f.constant());
			}
			case ADD, SUBTRACT, MULTIPLY, DIVIDE -> {
				if ((f.right() == null) == (f.constant() == null)) throw SalesPlan.invalid();
				int left = position(available, order, f.left(), "number");
				int right = f.right() == null ? -1 : position(available, order, f.right(), "number");
				var value = f.constant() == null ? null : (BigDecimal) RowFilters.constant("number", f.constant());
				if (value != null && f.op() == Op.DIVIDE && value.signum() == 0) throw SalesPlan.invalid();
				yield row -> arithmetic(f.op(), row[left], right < 0 ? value : row[right], index);
			}
			default -> throw SalesPlan.invalid();
		};
	}

	private static String period(Op op, Object value) {
		if (value == null) return null;
		var date = (LocalDate) RowFilters.typed("date", value);
		var month = YearMonth.from(date);
		return switch (op) {
			case YEAR -> Integer.toString(date.getYear());
			case QUARTER -> date.getYear() + "-Q" + ((date.getMonthValue() - 1) / 3 + 1);
			case MONTH -> month.toString();
			default -> throw SalesPlan.invalid();
		};
	}

	private static String join(Object a, Object b, String separator) {
		if (a == null || b == null) return null;
		String left = a.toString(), right = b.toString();
		if ((long)left.length() + right.length() + separator.length() > 4096)
			throw new RefreshPolicy.Rejected("计算字段拼接后超过 4096 字");
		return left + separator + right;
	}

	private static BigDecimal decimal(Object value) {
		var result = (BigDecimal) RowFilters.typed("number", value);
		if (result.precision() - (long)result.scale() > 38 || result.scale() > 64 || result.scale() < -38)
			throw new RefreshPolicy.Rejected("计算数值超出支持范围");
		return result;
	}

	private BigDecimal arithmetic(Op op, Object a, Object b, int index) {
		if (a == null || b == null) return null;
		var left = decimal(a);
		var right = decimal(b);
		if (op == Op.DIVIDE && right.signum() == 0) {
			zeroDivisors[index]++;
			return null;
		}
		var result = switch (op) {
			case ADD -> left.add(right);
			case SUBTRACT -> left.subtract(right);
			case MULTIPLY -> left.multiply(right);
			case DIVIDE -> left.divide(right, 12, RoundingMode.HALF_UP);
			default -> throw SalesPlan.invalid();
		};
		if (result.scale() > 12) result = result.setScale(12, RoundingMode.HALF_UP);
		return decimal(result.stripTrailingZeros());
	}

	int physicalCount() { return start; }
	List<Long> zeroDivisors() { return java.util.Arrays.stream(zeroDivisors).boxed().toList(); }

	void apply(Object[] row, Consumer<Object> charge) {
		for (int i = 0; i < functions.size(); i++) {
			var value = functions.get(i).apply(row);
			charge.accept(value);
			row[start + i] = value;
		}
	}
}
