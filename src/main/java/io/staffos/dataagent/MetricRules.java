package io.staffos.dataagent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Semantics.Op;
import io.staffos.dataagent.Semantics.Release;
import io.staffos.dataagent.Semantics.Spec;

/** 在授权模型及固定版本的指标树上判定汇总方式。只依据结构，不推测字段名或单位背后的业务含义。 */
final class MetricRules {
	record Policy(boolean additive, boolean rowRatio, String aggregation, String missing) {}
	record Match(String key, String name, String unit) {}
	record Assessment(Policy policy, String grain, int nodes, List<Match> equivalent, List<String> conflicts,
			List<String> pinned, List<String> issues) {
		void validateNames() {
			if (!conflicts.isEmpty()) throw Metadata.conflict();
		}

		void approve(boolean acknowledged) {
			validateNames();
			if (!equivalent.isEmpty() || policy.rowRatio() && !acknowledged) throw Metadata.conflict();
		}
	}

	// 乘除常数可能是单位换算，只有除数来自另一列时才标注。后续算术仍保留来源标识。
	static Set<String> ratios(Definition model) {
		var values = new HashSet<String>();
		for (var f : Calculations.formulas(model)) {
			switch (f.op()) {
				case ADD, SUBTRACT, MULTIPLY, DIVIDE -> {
					if (f.op() == Calculations.Op.DIVIDE && f.right() != null || values.contains(f.left()) || values.contains(f.right()))
						values.add(f.key());
				}
				default -> { }
			}
		}
		return values;
	}

	static Map<String,Policy> policies(Definition model, Map<String,Release> tree) {
		var ratios = ratios(model);
		var rules = new LinkedHashMap<String,Policy>();
		// 依赖解析固定为子节点在前。试算可同时包含草稿与现行版，两者分别计算。
		for (var r : tree.values()) {
			var s = r.spec();
			boolean risky = (s.op() == Op.SUM || s.op() == Op.AVG) && ratios.contains(s.field());
			boolean additive = s.op() == Op.COUNT || s.op() == Op.SUM && !risky;
			if (s.op().composite()) {
				var a = rules.get(s.left());
				var b = rules.get(s.right());
				if (a == null || b == null) throw SalesPlan.invalid();
				risky = a.rowRatio() || b.rowRatio();
				additive = (s.op() == Op.ADD || s.op() == Op.SUBTRACT) && a.additive() && b.additive();
			}
			rules.put(r.key(), new Policy(additive, risky, aggregation(s, additive, risky), missing(s)));
		}
		return rules;
	}

	private static String aggregation(Spec s, boolean additive, boolean risky) {
		if (risky) return "涉及逐行比值，按定义独立计算合计，不提供分组占比。";
		if (additive) return "互斥分组可加总。合计为正且分组对平时计算占比。";
		return switch (s.op()) {
			case DISTINCT -> "不同组可能包含同一对象，总计按全部记录重新去重。";
			case AVG -> "整体均值按全部非空明细计算，不平均各组均值。";
			case MIN, MAX -> "合计取全部有效记录的极值。";
			case DIVIDE, PERCENT -> "分别汇总分子、分母后相除，不累加分组比率。";
			case MULTIPLY -> "先分别汇总两侧指标，再相乘。";
			default -> "子指标不可直接加总，按整体范围重算。";
		};
	}

	private static String missing(Spec s) {
		return switch (s.op()) {
			case COUNT, DISTINCT -> "只计非空值，有记录但无匹配值记 0。";
			case SUM -> s.filtered() ? "有记录但无匹配数值记 0。" : "忽略空值，整组无有效值时留空。";
			case AVG, MAX, MIN -> "忽略空值，整组无有效值时留空。";
			case DIVIDE, PERCENT -> "分母为零或任一输入为空时留空。";
			default -> "任一输入为空时留空。";
		};
	}

	// 比较的是同模型同版本的实际运算。交换加法或乘法两侧不构成新口径，改名和改单位也不改变取数。
	static boolean same(Spec a, Spec b) {
		return same(a,b,List.of());
	}

	static boolean same(Spec a, Spec b, List<Warehouse.Field> fields) {
		if (!a.dataset().equals(b.dataset()) || a.version() != b.version() || a.op() != b.op()) return false;
		if (!a.op().composite())
			return Objects.equals(a.field(),b.field()) && MetricFilters.same(a,b,fields);
		return a.left().equals(b.left()) && a.right().equals(b.right())
			|| (a.op() == Op.ADD || a.op() == Op.MULTIPLY) && a.left().equals(b.right()) && a.right().equals(b.left());
	}

	static Assessment assess(Definition model, Release root, Map<String,Release> tree, List<Release> current, List<String> conflicts) {
		var policy = policies(model,tree).get(root.key());
		var duplicates = new ArrayList<Match>();
		var pinned = new ArrayList<String>();
		var issues = new ArrayList<String>();
		for (var r : current) {
			if (r.code().equals(root.code())) continue;
			if (same(root.spec(), r.spec(),model.fields())) duplicates.add(new Match(r.key(), r.spec().name(), r.spec().unit()));
			for (var node : tree.values())
				if (node.code().equals(r.code()) && r.version() > node.version())
					pinned.add(node.spec().name() + " v" + node.version() + "，当前 v" + r.version());
		}
		if (duplicates.stream().anyMatch(m -> !m.unit().equals(root.spec().unit())))
			issues.add("相同计算标了不同单位。改单位不会换算数值，请先在模型中换算。");
		if (policy.rowRatio()) issues.add("逐行比值的和或均值可能与整体比率不同。计算整体比率时请先分别求和，再用两个指标相除。");
		if (root.spec().op() == Op.SUM && "%".equals(root.spec().unit()))
			issues.add("单位为百分比，请确认每行含义是否允许相加。");
		if (root.spec().op().composite() && root.spec().left().equals(root.spec().right()))
			issues.add("两侧引用同一个指标版本，请核对是否重复计算。");
		return new Assessment(policy, model.grain(), tree.size(), duplicates, conflicts, pinned, issues);
	}
}
