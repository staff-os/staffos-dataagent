package io.staffos.dataagent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;

/** 数据准备只允许声明式步骤。依次追加、清洗、计算和筛选，最后在同一权限分区内去重。 */
final class Preparation {
	enum Op { TRIM, UPPER, LOWER, REPLACE, EMPTY_NULL, FILL, REQUIRE, TO_NUMBER, TO_DATE, ABS, ROUND }
	record Step(String key, Op op, String value, String replacement, String inputType) {
		boolean converts() { return op == Op.TO_DATE || op == Op.TO_NUMBER; }
	}
	record Append(String source, String view, Map<String,String> mapping) {}
	record Spec(List<Append> append, List<Step> steps, List<String> keys, String orderBy,
			@JsonInclude(JsonInclude.Include.NON_NULL) RowFilters.Rule filter,
			@JsonInclude(JsonInclude.Include.NON_EMPTY) List<Calculations.Formula> calculations,
			@JsonIgnore Definition original) {
		Spec { calculations = calculations == null ? List.of() : calculations; }
		Spec(List<Append> append, List<Step> steps, List<String> keys, String orderBy, Definition original) {
			this(append, steps, keys, orderBy, null, List.of(), original);
		}
		Spec bind(Definition d) { return new Spec(append, steps, keys, orderBy, filter, calculations, original == null ? d : original); }
		boolean uses(String id) { return append.stream().anyMatch(a -> id.equals(a.source())); }
		boolean changesRows(String key) {
			return filter != null && filter.uses(key) || keys.contains(key) || key.equals(orderBy) || steps.stream().anyMatch(s -> key.equals(s.key()) && s.op() == Op.REQUIRE);
		}
	}
	static final Set<String> SCOPE = Set.of("tenant_id","region","channel","batch_id");
	private static final Object DROP = new Object();

	static void validate(Definition d) {
		var p = d.preparation();
		if (p == null) return;
		if (p.append() == null || p.steps() == null || p.keys() == null || p.steps().size() > 24 || p.append().size() > 3
			|| p.keys().size() > 6 || new HashSet<>(p.keys()).size() != p.keys().size()
			|| p.keys().isEmpty() && (p.orderBy() != null || p.steps().isEmpty() && p.append().isEmpty() && p.filter() == null && p.calculations().isEmpty())) throw SalesPlan.invalid();
		var fields = d.fields().stream().collect(Collectors.toMap(Field::key,Function.identity()));
		var order = d.fields().stream().map(Field::key).toList();
		Calculations.compile(d, order);
		RowFilters.compile(p.filter(), d.fields(), order);
		var editable = new HashSet<>(fields.keySet());
		editable.removeAll(SCOPE);
		if (!editable.containsAll(p.keys()) || p.orderBy() != null && (!editable.contains(p.orderBy()) || p.keys().contains(p.orderBy())))
			throw SalesPlan.invalid();
		for (var f : p.calculations()) editable.remove(f.key());
		var origins = new HashSet<>(List.of(d.source() + "/" + d.view()));
		for (var a : p.append()) {
			if (a == null || !Datasets.label(a.source()) || !Warehouse.identifier(a.view()) || !origins.add(a.source()+"/"+a.view())
				|| a.mapping() == null || !a.mapping().keySet().equals(editable)
				|| a.mapping().values().stream().anyMatch(k -> !Warehouse.identifier(k) || SCOPE.contains(k))) throw SalesPlan.invalid();
		}
		var converted = new HashSet<String>();
		for (var s : p.steps()) {
			if (s == null || s.key() == null || !editable.contains(s.key()) || s.op() == null
				|| s.value() != null && !validText(s.value()) || s.replacement()!=null && !validText(s.replacement())) throw SalesPlan.invalid();
			if (s.converts()) {
				var f = fields.get(s.key());
				if (s.inputType()==null || !family(s.inputType()).equals("text") || !converted.add(s.key())
					|| s.op()==Op.TO_NUMBER && (!"DECIMAL".equals(f.type()) || f.role()!=Role.MEASURE)
					|| s.op()==Op.TO_DATE && (!"DATE".equals(f.type()) || f.role()!=Role.TIME)) throw SalesPlan.invalid();
			} else if (s.inputType()!=null) throw SalesPlan.invalid();
		}
		var types = raw(d).fields().stream().collect(Collectors.toMap(Field::key, f -> family(f.type())));
		for (var s : p.steps()) {
			String type = types.get(s.key());
			boolean ok = switch (s.op()) {
				case REQUIRE -> true;
				case TRIM, UPPER, LOWER, EMPTY_NULL, TO_DATE, TO_NUMBER -> type.equals("text");
				case REPLACE -> type.equals("text") && s.value()!=null && !s.value().isEmpty() && s.replacement()!=null;
				case FILL -> !"".equals(type) && s.value()!=null && !s.value().isBlank() && type.equals("text");
				case ABS -> type.equals("number");
				case ROUND -> type.equals("number") && s.value()!=null && s.value().matches("[0-9]");
			};
			if (!ok || s.op()!=Op.REPLACE && s.replacement()!=null ||
				s.op()!=Op.ROUND && s.op()!=Op.REPLACE && s.op()!=Op.FILL && s.value()!=null) throw SalesPlan.invalid();
			if (s.converts()) types.put(s.key(),s.op()==Op.TO_DATE?"date":"number");
		}
	}

	private static boolean validText(String text) {
		return text.length() <= 128 && text.chars().noneMatch(Character::isISOControl);
	}

	private static String family(String type) {
		if (type == null) throw SalesPlan.invalid();
		return Federation.family(type);
	}

	static Definition raw(Definition d) {
		if (d.preparation() == null) return d;
		var originals = d.preparation().steps().stream().filter(Step::converts).collect(Collectors.toMap(Step::key,Step::inputType));
		var fields = d.fields().subList(0,d.fields().size()-d.preparation().calculations().size()).stream().map(f -> originals.containsKey(f.key())
			? new Field(f.key(),f.name(),Role.DIMENSION,originals.get(f.key()),f.description()) : f).toList();
		return new Definition(d.name(),d.source(),d.view(),fields,d.grain(),d.join(),d.relatedFields());
	}

	static void checkMapping(Definition raw, Append source, List<Field> available) {
		var types = available.stream().collect(Collectors.toMap(Field::key,Field::type));
		for (var field : raw.fields()) {
			if (SCOPE.contains(field.key())) continue;
			var key = source.mapping().get(field.key());
			var type = types.get(key);
			if (type == null || !field.type().equals(type) && (family(type).isEmpty() || !family(type).equals(family(field.type()))))
				throw SalesPlan.invalid();
		}
	}

	static Object apply(Step step, Object value) {
		boolean missing = value == null || value instanceof String s && s.isBlank();
		if (step.op()==Op.REQUIRE) return missing ? DROP : value;
		if (step.op()==Op.FILL && missing) return step.value();
		if (value==null) return null;
		var text = value.toString();
		try {
			return switch (step.op()) {
				case TRIM -> text.strip();
				case UPPER -> text.toUpperCase(Locale.ROOT);
				case LOWER -> text.toLowerCase(Locale.ROOT);
				case EMPTY_NULL -> missing ? null : value;
				case REPLACE -> replace(text,step);
				case ABS -> new BigDecimal(text).abs();
				case ROUND -> new BigDecimal(text).setScale(Integer.parseInt(step.value()),RoundingMode.HALF_UP);
				case TO_DATE -> LocalDate.parse(text.strip());
				case TO_NUMBER -> number(text.strip());
				default -> value;
			};
		} catch (ArithmeticException | NumberFormatException | java.time.DateTimeException e) {
			throw new RefreshPolicy.Rejected("字段 " + step.key() + " 无法完成类型转换");
		}
	}

	static boolean discarded(Object value) { return value == DROP; }

	private static BigDecimal number(String text) {
		if (!text.matches("[+-]?[0-9]{1,38}([.][0-9]{1,12})?")) throw new NumberFormatException();
		return new BigDecimal(text);
	}

	private static String replace(String text, Step s) {
		if (text.length() > 65536 || s.replacement().length()>s.value().length()
			&& (long)text.length()*s.replacement().length()/s.value().length()>65536)
			throw new RefreshPolicy.Rejected("替换后字段可能过长");
		return text.replace(s.value(),s.replacement());
	}
}
