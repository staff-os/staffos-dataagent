package io.staffos.dataagent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Service;

import io.staffos.dataagent.Explorer.Item;
import io.staffos.dataagent.Explorer.Query;
import io.staffos.dataagent.Explorer.Result;
import io.staffos.dataagent.Semantics.Op;
import io.staffos.dataagent.StaffAccess.Actor;

@Service
class Attribution {
	record Input(Query query, String batch, String first) {
	}

	record Periods(BigDecimal prior, BigDecimal value) {
		BigDecimal change() {
			return value.subtract(prior);
		}

		static Periods from(Item item) {
			return new Periods(zero(item.prior()), zero(item.value()));
		}
	}

	record Effect(String name, BigDecimal amount) {
	}

	record Branch(List<String> labels, Map<String, Periods> evidence, List<Effect> effects,
		BigDecimal change, BigDecimal contribution, BigDecimal frozen, boolean singlePeriod) {
	}

	record Report(String batch, String unit, boolean ratio, BigDecimal change, List<Effect> effects,
		List<Branch> branches, BigDecimal rounding, BigDecimal reconciled) {
	}

	private static final List<String> PAID = List.of("PAID@1", "PAY_COUNT@1");
	private static final List<String> REFUND = List.of("REFUND@1", "RETURN_COUNT@1");
	private final Explorer explorer;

	Attribution(Explorer explorer) {
		this.explorer = explorer;
	}

	Report run(Actor actor, Input input) {
		actor.require("study:attribute");
		actor.require("study:run");
		actor.require("study:read");
		var q = input.query();
		if (q == null || q.metric() == null || input.batch() == null || q.compare() == null || q.compare() == Explorer.Compare.NONE
			|| !("region".equals(input.first()) || "channel".equals(input.first()))) throw SalesPlan.invalid();
		var metrics = switch (q.metric()) {
			case "NET@2" -> List.of(PAID.get(0), PAID.get(1), REFUND.get(0), REFUND.get(1));
			case "PAID@1", "PAY_AVG@1" -> PAID;
			case "REFUND@1", "RETURN_AVG@1" -> REFUND;
			case "RETURN_RATE@1" -> List.of("REFUND@1", "PAID@1");
			default -> throw SalesPlan.invalid();
		};
		var base = explorer.run(actor, q);
		if (!input.batch().equals(base.batch())) throw Metadata.conflict();
		if (base.total().change() == null) throw SalesPlan.invalid();
		var groups = List.of(input.first(), "region".equals(input.first()) ? "channel" : "region");
		var parts = new LinkedHashMap<String, Result>();
		for (String metric : metrics) {
			var part = explorer.run(actor, new Query(metric, groups, q.filters(), q.time(), q.start(), q.end(), q.compare()));
			if (!input.batch().equals(part.batch()) || !Objects.equals(part.prior(), base.prior())) throw Metadata.conflict();
			parts.put(metric, part);
		}
		return explain(base, metrics, parts);
	}

	private Report explain(Result base, List<String> metrics, Map<String, Result> parts) {
		var op = base.metric().spec().op();
		boolean ratio = op == Op.PERCENT || op == Op.DIVIDE;
		var total = base.total().change();
		var branches = new ArrayList<Branch>();
		var sums = new LinkedHashMap<String, BigDecimal>();
		var matrix = new LinkedHashMap<List<String>, Map<String, Periods>>();
		for (String metric : metrics) {
			for (var row : parts.get(metric).rows()) {
				var cells = matrix.computeIfAbsent(row.labels(), key -> new LinkedHashMap<>());
				if (cells.put(metric, Periods.from(row)) != null) throw Metadata.conflict();
			}
		}
		// 按标签关联，不依赖各个指标的排序。只有完整封账批次中缺失的一侧才按零处理。
		var primary = parts.get(metrics.get(0));
		for (var row : primary.rows()) {
			var cell = matrix.get(row.labels());
			if (cell.size() != metrics.size()) throw Metadata.conflict();
			var effects = new ArrayList<Effect>();
			if (ratio) {
				effects.addAll(ratio(op, Periods.from(primary.total()), Periods.from(parts.get(metrics.get(1)).total()),
					cell.get(metrics.get(0)), cell.get(metrics.get(1))));
			} else {
				if (cell.containsKey("PAID@1")) effects.addAll(split("收款", cell.get("PAID@1"), cell.get("PAY_COUNT@1"), false));
				if (cell.containsKey("REFUND@1")) effects.addAll(split("退款", cell.get("REFUND@1"), cell.get("RETURN_COUNT@1"), metrics.size() == 4));
			}
			for (var e : effects) sums.merge(e.name(), e.amount(), BigDecimal::add);
			var delta = effects.stream().map(Effect::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
			branches.add(new Branch(row.labels(), cell, effects, delta, Explorer.calculate(Op.PERCENT, delta, total),
				ratio ? Explorer.calculate(op, primary.total().value().subtract(cell.get(metrics.get(0)).change()),
					parts.get(metrics.get(1)).total().value().subtract(cell.get(metrics.get(1)).change()))
					: base.total().value().subtract(delta), row.value() == null || row.prior() == null));
		}
		if (branches.size() != matrix.size()) throw Metadata.conflict();
		branches.sort(Comparator.comparing((Branch b) -> b.change().abs()).reversed());
		var explained = sums.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
		var rounding = total.subtract(explained);
		// 比率的两期原值各保留六位小数，拆解时单列显示舍入差，不向业务因素摊派。
		if (ratio ? rounding.abs().compareTo(new BigDecimal("0.000002")) > 0 : rounding.signum() != 0) throw Metadata.conflict();
		var effects = sums.entrySet().stream().map(e -> new Effect(e.getKey(), e.getValue())).toList();
		return new Report(base.batch(), op == Op.PERCENT ? "个百分点" : base.metric().spec().unit(), ratio, total, effects,
			branches, rounding, explained.add(rounding));
	}

	// 金额 = 笔数 × 笔均。对两种替换顺序取平均，先用精确金额和笔数计算，最后才舍入。
	static List<Effect> split(String kind, Periods amount, Periods count, boolean deduct) {
		var delta = deduct ? amount.change().negate() : amount.change();
		var old = count.prior();
		var now = count.value();
		if (old.signum() == 0 || now.signum() == 0) {
			if (old.signum() == 0 && amount.prior().signum() != 0 || now.signum() == 0 && amount.value().signum() != 0)
				throw Metadata.conflict();
			if (old.signum() == 0 && now.signum() == 0) return List.of();
			return List.of(new Effect(kind + (old.signum() == 0 ? "新增" : "退出"), delta));
		}
		var volume = count.change().multiply(amount.value().multiply(old).add(amount.prior().multiply(now)))
			.divide(old.multiply(now).multiply(BigDecimal.valueOf(2)), 6, RoundingMode.HALF_UP);
		if (deduct) volume = volume.negate();
		return List.of(new Effect(kind + "笔数", volume), new Effect("笔均" + kind, delta.subtract(volume)));
	}

	// 整体 U/D 的对称分解。各组分子、分母的差额使用全局权重，不能把局部比率直接相加。
	static List<Effect> ratio(Op op, Periods u, Periods d, Periods partU, Periods partD) {
		if (d.prior().signum() <= 0 || d.value().signum() <= 0) throw SalesPlan.invalid();
		var scale = op == Op.PERCENT ? BigDecimal.valueOf(100) : BigDecimal.ONE;
		var divisor = d.prior().multiply(d.value()).multiply(BigDecimal.valueOf(2));
		var numerator = partU.change().multiply(scale).multiply(d.prior().add(d.value())).divide(divisor, 12, RoundingMode.HALF_UP);
		var denominator = partD.change().negate().multiply(scale).multiply(u.prior().add(u.value())).divide(divisor, 12, RoundingMode.HALF_UP);
		return List.of(new Effect("分子变化", numerator), new Effect("分母变化", denominator));
	}

	private static BigDecimal zero(BigDecimal x) {
		return x == null ? BigDecimal.ZERO : x;
	}
}
