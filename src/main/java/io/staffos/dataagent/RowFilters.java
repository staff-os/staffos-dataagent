package io.staffos.dataagent;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import io.staffos.dataagent.Warehouse.Field;

/** 模型固定筛选只在当前授权行中执行。常量随草稿一起校验，逐行计算不拼接 SQL。 */
final class RowFilters {
	enum Mode { ALL, ANY }
	enum Op { EQ, NE, GT, GE, LT, LE, BETWEEN, IN, NOT_IN, STARTS, CONTAINS, IS_NULL, NOT_NULL }
	record Term(String key, Op op, List<String> values) {}
	record Group(Mode mode, List<Term> terms) {}
	record Rule(Mode mode, List<Group> groups) {
		boolean uses(String key) {
			return groups.stream().anyMatch(g -> g.terms().stream().anyMatch(t -> key.equals(t.key())));
		}
	}

	private static final Pattern DECIMAL = Pattern.compile("[+-]?[0-9]{1,38}(?:\\.[0-9]{1,12})?");
	private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

	static RowFilters compile(Rule rule, List<Field> fields, List<String> keys) {
		if (rule == null) return new RowFilters(Mode.ALL, List.of());
		if (rule.mode() == null || rule.groups() == null || rule.groups().isEmpty() || rule.groups().size() > 4) throw SalesPlan.invalid();
		Map<String, Field> byKey = fields.stream().collect(Collectors.toMap(Field::key, Function.identity()));
		var ready = new ArrayList<Predicate<Object[]>>();
		for (var group : rule.groups()) {
			if (group == null || group.mode() == null || group.terms() == null || group.terms().isEmpty()
				|| group.terms().size() > 6) throw SalesPlan.invalid();
			var terms = new ArrayList<Predicate<Object[]>>();
			for (var t : group.terms()) {
				if (t == null || t.key() == null || Preparation.SCOPE.contains(t.key()) || t.op() == null || t.values() == null)
					throw SalesPlan.invalid();
				var field = byKey.get(t.key());
				int index = keys.indexOf(t.key());
				if (field == null || index < 0) throw SalesPlan.invalid();
				var test = predicate(t, field);
				terms.add(row -> test.test(row[index]));
			}
			ready.add(row -> {
				boolean all = group.mode() == Mode.ALL;
				for (var test : terms) if (test.test(row) != all) return !all;
				return all;
			});
		}
		return new RowFilters(rule.mode(), ready);
	}

	static List<Object> constants(Term term, Field field) {
		String family = Federation.family(field.type());
		int n = term.values().size();
		boolean valid = switch (term.op()) {
			case IS_NULL, NOT_NULL -> n == 0;
			case CONTAINS, STARTS -> n == 1 && family.equals("text");
			case EQ, NE -> n == 1 && !family.isEmpty();
			case IN, NOT_IN -> n >= 1 && n <= 20 && !family.isEmpty();
			case GT, GE, LT, LE -> n == 1 && (family.equals("date") || family.equals("number"));
			case BETWEEN -> n == 2 && (family.equals("date") || family.equals("number"));
		};
		if (!valid) throw SalesPlan.invalid();
		if (n == 0) return List.of();
		var constants = term.values().stream().map(v -> constant(family, v)).toList();
		Object first = constants.get(0);
		if (term.op() == Op.BETWEEN && compare(first, constants.get(1)) > 0) throw SalesPlan.invalid();
		return constants;
	}

	private static Predicate<Object> predicate(Term term, Field field) {
		var constants = constants(term,field);
		if (term.op() == Op.IS_NULL) return v -> v == null;
		if (term.op() == Op.NOT_NULL) return v -> v != null;
		var first = constants.get(0);
		var family = Federation.family(field.type());
		// 与数据库的空值语义一致，不等于和排除列表也不会选中 NULL。
		return value -> {
			if (value == null) return false;
			Object current = typed(family, value);
			return switch (term.op()) {
				case EQ -> compare(current, first) == 0;
				case NE -> compare(current, first) != 0;
				case GT -> compare(current, first) > 0;
				case GE -> compare(current, first) >= 0;
				case LT -> compare(current, first) < 0;
				case LE -> compare(current, first) <= 0;
				case BETWEEN -> compare(current, first) >= 0 && compare(current, constants.get(1)) <= 0;
				case IN, NOT_IN -> {
					boolean found = false;
					for (var option : constants) if (compare(current, option) == 0) { found = true; break; }
					yield found == (term.op() == Op.IN);
				}
				case CONTAINS -> current.toString().contains(first.toString());
				case STARTS -> current.toString().startsWith(first.toString());
				default -> throw SalesPlan.invalid();
			};
		};
	}

	static Object constant(String family, String value) {
		if (value == null || value.isEmpty() || value.length() > 128 || value.chars().anyMatch(Character::isISOControl))
			throw SalesPlan.invalid();
		if (family.equals("number") && !DECIMAL.matcher(value).matches() || family.equals("date") && !DATE.matcher(value).matches())
			throw SalesPlan.invalid();
		var typed = typed(family, value);
		if (typed instanceof LocalDate day && day.getYear() < 1) throw SalesPlan.invalid();
		return typed;
	}

	static Object typed(String family, Object value) {
		try {
			return switch (family) {
				case "text" -> value.toString();
				case "number" -> value instanceof BigDecimal b ? b : new BigDecimal(value.toString());
				case "date" -> value instanceof LocalDate d ? d : value instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.parse(value.toString());
				default -> throw SalesPlan.invalid();
			};
		} catch (DateTimeParseException | NumberFormatException e) {
			throw SalesPlan.invalid();
		}
	}

	private static int compare(Object a, Object b) {
		if (a instanceof BigDecimal n) return n.compareTo((BigDecimal) b);
		if (a instanceof LocalDate d) return d.compareTo((LocalDate) b);
		return a.toString().compareTo(b.toString());
	}

	private final Mode mode;
	private final List<Predicate<Object[]>> groups;
	private final long[] hits;
	private long rejected;

	private RowFilters(Mode mode, List<Predicate<Object[]>> groups) {
		this.mode = mode;
		this.groups = groups;
		this.hits = new long[groups.size()];
	}

	boolean keep(Object[] row) {
		int count = 0;
		for (int i = 0; i < groups.size(); i++) {
			if (groups.get(i).test(row)) {
				hits[i]++;
				count++;
			}
		}
		boolean keep = mode == Mode.ALL ? count == groups.size() : count > 0;
		if (!keep) rejected++;
		return keep;
	}

	long rejected() { return rejected; }
	List<Long> hits() { return java.util.Arrays.stream(hits).boxed().toList(); }
}
