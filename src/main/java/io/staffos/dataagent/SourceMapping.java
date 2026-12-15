package io.staffos.dataagent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.ModelJoin.Arm;
import io.staffos.dataagent.ModelJoin.Pair;
import io.staffos.dataagent.Warehouse.Field;

/** 每次只替换一个输入位置。同一张表在不同角色出现时，不连带修改其他角色。 */
final class SourceMapping {
	enum Kind { MAIN, JOIN, APPEND }
	record Part(Kind kind, int position, String source, String view) {
		boolean main() { return kind == Kind.MAIN; }
		boolean joined(int i) { return kind == Kind.JOIN && position == i; }
		boolean parent(int i) { return main() && i == 0 || joined(i); }
	}
	record Choice(Field field, List<String> uses, List<String> options, String suggestion) {}
	record Outline(Part original, Part target, List<Field> available, List<Choice> required) {}

	static List<Part> parts(Definition d) {
		var result = new ArrayList<Part>();
		result.add(new Part(Kind.MAIN, 0, d.source(), d.view()));
		if (d.join() != null) {
			int i = 1;
			for (var a : ModelJoin.arms(d))
				result.add(new Part(Kind.JOIN, i++, a.source() == null ? d.source() : a.source(), a.view()));
		}
		if (d.preparation() != null) {
			int i = 1;
			for (var a : d.preparation().append()) result.add(new Part(Kind.APPEND, i++, a.source(), a.view()));
		}
		return result;
	}

	static boolean compatible(Field from, Field to) {
		String family = Federation.family(from.type());
		return from.type().equals(to.type()) || !family.isEmpty() && family.equals(Federation.family(to.type()));
	}

	private static Map<String,Field> index(List<Field> fields) {
		return fields.stream().collect(Collectors.toMap(Field::key, Function.identity()));
	}

	static Outline outline(Definition model, Part part, Part target, List<Field> before, List<Field> after, boolean file) {
		var used = uses(model, part);
		var old = index(before);
		var available = after.stream().filter(f -> !Preparation.SCOPE.contains(f.key())).toList();
		var required = new ArrayList<Choice>();
		for (var entry : used.entrySet()) {
			if (Preparation.SCOPE.contains(entry.getKey())) continue;
			var from = old.get(entry.getKey());
			if (from == null) throw Metadata.conflict();
			var options = available.stream().filter(f -> compatible(from, f)).toList();
			// 文件物理列号只代表顺序，互换同类型列时不能复用旧列号。
			var match = options.stream().filter(f -> file ? from.name().equals(f.name()) : from.key().equals(f.key())).toList();
			String suggestion = match.size() == 1 ? match.get(0).key() : null;
			required.add(new Choice(from, List.copyOf(entry.getValue()), options.stream().map(Field::key).toList(), suggestion));
		}
		return new Outline(part, target, available, required);
	}

	static Map<String,Set<String>> uses(Definition d, Part part) {
		var used = new LinkedHashMap<String,Set<String>>();
		var aliases = new LinkedHashSet<String>();
		var arms = d.join() == null ? List.<Arm>of() : ModelJoin.arms(d);
		for (int i = 0; i < arms.size(); i++) {
			var a = arms.get(i);
			aliases.addAll(a.outputs().keySet());
			for (var pair : a.pairs()) {
				if (part.parent(a.origin())) use(used, pair.leftKey(), "关联维表 " + (i + 1));
				if (part.joined(i + 1)) use(used, pair.rightKey(), "匹配键");
			}
		}
		var raw = Preparation.raw(d);
		for (var f : raw.fields()) {
			if (part.main() && !aliases.contains(f.key())) use(used, f.key(), f.name());
			if (part.kind() == Kind.JOIN) use(used, arms.get(part.position()-1).outputs().get(f.key()), f.name());
			if (part.kind() == Kind.APPEND)
				use(used, d.preparation().append().get(part.position()-1).mapping().get(f.key()), f.name());
		}
		return used;
	}

	private static void use(Map<String,Set<String>> index, String key, String label) {
		if (key != null) index.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(label);
	}

	private final Definition old;
	private final Part part;
	private final Part next;
	private final Map<String,String> mapping;
	private final Map<String,Field> physical;
	private final Map<String,String> renamed = new LinkedHashMap<>();
	private final Map<String,String> types = new LinkedHashMap<>();

	SourceMapping(Definition d, Outline outline, List<Field> columns, Map<String,String> mapping) {
		this.old = d;
		this.part = outline.original();
		this.next = outline.target();
		this.mapping = mapping;
		this.physical = index(columns);
		if (mapping == null || mapping.size() != outline.required().size()
			|| mapping.values().stream().distinct().count() != mapping.size()) throw SalesPlan.invalid();
		for (var choice : outline.required()) {
			String match = mapping.get(choice.field().key());
			if (!Warehouse.identifier(match) || !choice.options().contains(match)) throw SalesPlan.invalid();
		}
		// 主表物理列名也是模型键。关联表只替换来源列，保留输出别名。
		if (part.main()) {
			var raw = Preparation.raw(d);
			for (var f : raw.fields()) {
				if (mapping.containsKey(f.key())) renamed.put(f.key(), mapping.get(f.key()));
				if (mapping.containsKey(f.key()) || Preparation.SCOPE.contains(f.key()))
					types.put(f.key(), physical.get(column(f.key())).type());
			}
		}
		if (part.kind() == Kind.JOIN)
			ModelJoin.arms(d).get(part.position()-1).outputs().forEach((k,v) -> types.put(k, physical.get(column(v)).type()));
	}

	Map<String,String> renamed() { return renamed; }
	private String column(String key) { return mapping.getOrDefault(key, key); }
	private String key(String oldKey) { return oldKey == null ? null : renamed.getOrDefault(oldKey, oldKey); }

	Definition build() {
		var arms = old.join() == null ? List.<Arm>of() : ModelJoin.arms(old);
		var links = new ArrayList<Arm>();
		String main = part.main() ? next.source() : old.source();
		for (int i = 0; i < arms.size(); i++) links.add(arm(i+1, arms.get(i), main));
		Arm first = links.isEmpty() ? null : links.get(0);
		var relation = first == null ? null : new ModelJoin.Relation(first.view(), first.leftKey(), first.rightKey(), first.kind(),
			first.source(), links.subList(1, links.size()), first.more());
		var casts = new LinkedHashSet<String>();
		if (old.preparation() != null)
			old.preparation().steps().stream().filter(Preparation.Step::converts).forEach(s -> casts.add(s.key()));
		var fields = old.fields().stream().map(f -> new Field(key(f.key()), f.name(), f.role(),
			casts.contains(f.key()) ? f.type() : types.getOrDefault(f.key(), f.type()), f.description())).toList();
		var definition = new Definition(old.name(), main, part.main() ? next.view() : old.view(),
			fields, old.grain(), relation, first == null ? Map.of() : first.outputs(), preparation());
		Datasets.checkDefinition(definition);
		Preparation.validate(definition);
		return definition;
	}

	private Arm arm(int i, Arm a, String main) {
		String source = part.joined(i) ? next.source() : a.source() == null ? old.source() : a.source();
		// 同库关系采用隐含主连接的旧格式。迁移主表时原维表保持在原连接。
		if (i == 1 && source.equals(main)) source = null;
		var fields = new LinkedHashMap<String,String>();
		a.outputs().forEach((alias,v) -> fields.put(alias, part.joined(i) ? column(v) : v));
		var pairs = a.pairs().stream().map(p -> new Pair(
			part.parent(a.origin()) ? column(p.leftKey()) : p.leftKey(),
			part.joined(i) ? column(p.rightKey()) : p.rightKey())).toList();
		return new Arm(source, part.joined(i) ? next.view() : a.view(), pairs.get(0).leftKey(),
			pairs.get(0).rightKey(), a.kind(), fields, pairs.subList(1,pairs.size()), a.parent());
	}

	private Preparation.Spec preparation() {
		var p = old.preparation();
		if (p == null) return null;
		var append = new ArrayList<Preparation.Append>();
		for (var a : p.append()) {
			boolean replacing = part.kind() == Kind.APPEND && part.position() == append.size() + 1;
			var values = new LinkedHashMap<String,String>();
			a.mapping().forEach((k,v) -> values.put(key(k), replacing ? column(v) : v));
			append.add(new Preparation.Append(replacing ? next.source() : a.source(), replacing ? next.view() : a.view(), values));
		}
		var steps = p.steps().stream().map(s -> new Preparation.Step(key(s.key()), s.op(), s.value(), s.replacement(),
			s.converts() ? types.getOrDefault(s.key(), s.inputType()) : null)).toList();
		var formulas = p.calculations().stream().map(c -> new Calculations.Formula(c.key(), c.name(), c.op(), key(c.left()),
			key(c.right()), c.constant(), filter(c.condition()), c.yes(), c.no())).toList();
		return new Preparation.Spec(append, steps, p.keys().stream().map(this::key).toList(), key(p.orderBy()),
			filter(p.filter()), formulas, null);
	}

	private RowFilters.Rule filter(RowFilters.Rule rule) {
		if (rule == null) return null;
		return new RowFilters.Rule(rule.mode(), rule.groups().stream().map(g -> new RowFilters.Group(g.mode(),
			g.terms().stream().map(t -> new RowFilters.Term(key(t.key()), t.op(), t.values())).toList())).toList());
	}
}
