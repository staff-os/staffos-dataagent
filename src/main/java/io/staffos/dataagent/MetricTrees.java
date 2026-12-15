package io.staffos.dataagent;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Component;

import io.staffos.dataagent.Explorer.Query;
import io.staffos.dataagent.Explorer.Result;
import io.staffos.dataagent.Semantics.Op;
import io.staffos.dataagent.StaffAccess.Actor;

@Component
class MetricTrees {
	record Input(Query query, String batch) {
	}

	record Node(String metric, String name, String unit, Op op, List<String> labels, BigDecimal prior, BigDecimal value,
		BigDecimal effect, BigDecimal share, BigDecimal residual, String note, List<Node> children) {
	}

	record Report(String batch, String unit, Node root) {
	}

	private final Explorer explorer;

	MetricTrees(Explorer explorer) {
		this.explorer = explorer;
	}

	Report run(Actor actor, Input input) {
		actor.require("study:read");
		actor.require("study:run");
		actor.require("study:tree");
		var q = input.query();
		if (q == null || q.compare() == null || q.compare() == Explorer.Compare.NONE) throw SalesPlan.invalid();
		var parts = explorer.components(actor, q);
		var root = parts.get(q.metric());
		if (!Objects.equals(root.batch(), input.batch())) throw Metadata.conflict();
		var spec = root.metric().spec();
		var build = new Builder(parts, root.total().change());
		return new Report(root.batch(), spec.op() == Op.PERCENT ? "个百分点" : spec.unit(), build.branch(root, BigDecimal.ONE));
	}

	// 两种替换顺序取平均，交互项平分。系数沿公式路径累乘，每层都换算为根指标单位。
	record Weights(BigDecimal left, BigDecimal right) {
	}

	private static final BigDecimal TWO = BigDecimal.valueOf(2);
	private static final MathContext MC = MathContext.DECIMAL128;

	static Weights weights(Op op, BigDecimal x0, BigDecimal x1, BigDecimal y0, BigDecimal y1) {
		return switch (op) {
			case ADD -> new Weights(BigDecimal.ONE, BigDecimal.ONE);
			case SUBTRACT -> new Weights(BigDecimal.ONE, BigDecimal.ONE.negate());
			case MULTIPLY -> new Weights(y0.add(y1).divide(TWO), x0.add(x1).divide(TWO));
			case DIVIDE, PERCENT -> {
				if (y0.signum() <= 0 || y1.signum() <= 0) yield null;
				var factor = (op == Op.PERCENT ? BigDecimal.valueOf(100) : BigDecimal.ONE)
					.divide(TWO.multiply(y0).multiply(y1), MC);
				yield new Weights(factor.multiply(y0.add(y1), MC), factor.multiply(x0.add(x1).negate(), MC));
			}
			default -> throw SalesPlan.invalid();
		};
	}

	private static class Builder {
		final Map<String, Result> parts;
		final BigDecimal change;
		int count;

		Builder(Map<String, Result> parts, BigDecimal change) {
			this.parts = parts;
			this.change = change;
		}

		Node branch(Result r, BigDecimal weight) {
			var s = r.metric().spec();
			var total = r.total();
			var children = new ArrayList<Node>();
			String note = "";
			if (total.change() == null) {
				note = "缺少可比值或分母为零，本层无法分解";
			} else if (s.op().composite()) {
				var left = parts.get(s.left());
				var right = parts.get(s.right());
				var w = weights(s.op(), left.total().prior(), left.total().value(), right.total().prior(), right.total().value());
				if (w == null) note = "分母为非正数，保留本层变化";
				else {
					children.add(branch(left, weight.multiply(w.left(), MC)));
					children.add(branch(right, weight.multiply(w.right(), MC)));
				}
			} else if (s.op() != Op.SUM && s.op() != Op.COUNT) {
				note = "非可加指标，保留整体影响";
			} else if (r.query().groups().contains(r.query().time())) {
				note = "两期日期无法直接对齐，请选择业务维度";
			} else if (!r.rows().isEmpty()) {
				boolean sealed = s.dataset().equals("sales") && s.version() == 1;
				if (!sealed && r.rows().stream().anyMatch(row -> row.change() == null))
					note = "存在单期缺值，未将缺失数据当作零";
				else children.addAll(groups(r, r.rows(), 1, weight, sealed));
			}
			return node(r, List.of(), total.prior(), total.value(), weight, note, children);
		}

		List<Node> groups(Result r, List<Explorer.Item> rows, int depth, BigDecimal weight, boolean sealed) {
			var partitions = new LinkedHashMap<List<String>, List<Explorer.Item>>();
			for (var row : rows) partitions.computeIfAbsent(row.labels().subList(0, depth), k -> new ArrayList<>()).add(row);
			var output = new ArrayList<Node>();
			partitions.forEach((labels, entries) -> {
				var prior = BigDecimal.ZERO;
				var value = BigDecimal.ZERO;
				boolean missing = false;
				for (var row : entries) {
					if (row.change() == null) missing = true;
					if (row.prior() != null) prior = prior.add(row.prior());
					if (row.value() != null) value = value.add(row.value());
				}
				var next = depth == r.query().groups().size() ? List.<Node>of() : groups(r, entries, depth + 1, weight, sealed);
				output.add(node(r, labels, prior, value, weight, missing && sealed ? "封账期无记录按零计" : "", next));
			});
			output.sort(Comparator.comparing((Node n) -> n.effect().abs()).reversed());
			return output;
		}

		Node node(Result r, List<String> labels, BigDecimal prior, BigDecimal value, BigDecimal weight, String note, List<Node> children) {
			if (++count > 16000) throw SalesPlan.invalid();
			var spec = r.metric().spec();
			var delta = Explorer.calculate(Op.SUBTRACT, value, prior);
			var effect = delta == null ? null : delta.multiply(weight, MC).setScale(6, RoundingMode.HALF_UP);
			var residual = children.isEmpty() ? null : effect.subtract(children.stream().map(Node::effect).reduce(BigDecimal.ZERO, BigDecimal::add));
			return new Node(r.metric().key(), spec.name(), spec.unit(), spec.op(), labels, prior, value, effect,
				Explorer.calculate(Op.PERCENT, effect, change), residual, note, children);
		}
	}
}
