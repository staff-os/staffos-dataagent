package io.staffos.dataagent;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.springframework.stereotype.Service;

import io.staffos.dataagent.Explorer.Query;
import io.staffos.dataagent.Explorer.Result;
import io.staffos.dataagent.Semantics.Op;
import io.staffos.dataagent.StaffAccess.Actor;

@Service
class Diagnosis {
	record Driver(List<String> labels, BigDecimal change, BigDecimal contribution, boolean singlePeriod) {
	}

	record Factor(String metric, BigDecimal value, BigDecimal prior, BigDecimal effect) {
	}

	record Analysis(Result result, List<Driver> drivers, List<Factor> factors, String reason, BigDecimal reconciled) {
	}

	private final Explorer explorer;

	Diagnosis(Explorer explorer) {
		this.explorer = explorer;
	}

	Analysis run(Actor actor, Query query) {
		actor.require("study:run");
		actor.require("study:read");
		var result = explorer.run(actor, query);
		var total = result.total().change();
		if (total == null) return unavailable(result, "需要两期都有数值才能解释变化。");
		var factors = new ArrayList<Factor>();
		if ("NET@2".equals(query.metric())) {
			for (String metric : List.of("PAID@1", "REFUND@1")) {
				var part = explorer.run(actor, new Query(metric, List.of(), query.filters(), query.time(), query.start(), query.end(), query.compare()));
				if (result.batch() == null || !result.batch().equals(part.batch()) || part.total().change() == null) throw Metadata.conflict();
				var item = part.total();
				factors.add(new Factor(metric, item.value(), item.prior(), metric.startsWith("PAID") ? item.change() : item.change().negate()));
			}
			if (sum(factors.stream().map(Factor::effect).toList()).compareTo(total) != 0) throw Metadata.conflict();
		}
		if (query.time() != null && query.groups().contains(query.time()))
			return new Analysis(result, List.of(), factors, "日期轴显示两期真实日期。请按业务维度拆解同组差额。", null);
		if (result.rows().isEmpty()) return new Analysis(result, List.of(), factors, "请选择维度拆解变化。", null);
		var op = result.metric().spec().op();
		if (op != Op.SUM && op != Op.COUNT && !"NET@2".equals(query.metric()))
			return unavailable(result, "此指标不满足分组可加条件，请直接比较各组数值。");

		var drivers = new ArrayList<Driver>();
		for (var item : result.rows()) {
			boolean incomplete = item.value() == null || item.prior() == null;
			// 仅内置完整销售账本可将单期缺组按零补齐，外部视图无法判断是缺失还是零。
			if (incomplete && !Semantics.SALES.contains(result.metric()))
				return unavailable(result, "分组存在缺失值，暂不推断它对总变化的影响。");
			var delta = incomplete ? zero(item.value()).subtract(zero(item.prior())) : item.change();
			drivers.add(new Driver(item.labels(), delta, Explorer.calculate(Op.PERCENT, delta, total), incomplete));
		}
		drivers.sort(Comparator.comparing((Driver d) -> d.change().abs()).reversed());
		var checked = sum(drivers.stream().map(Driver::change).toList());
		if (checked.compareTo(total) != 0) return unavailable(result, "分组变化合计与总变化未对平，请检查数据口径。");
		return new Analysis(result, drivers, factors, null, checked);
	}

	private static Analysis unavailable(Result result, String reason) {
		return new Analysis(result, List.of(), List.of(), reason, null);
	}

	private static BigDecimal sum(List<BigDecimal> values) {
		return values.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
	}

	private static BigDecimal zero(BigDecimal value) {
		return value == null ? BigDecimal.ZERO : value;
	}
}
