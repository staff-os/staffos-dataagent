package io.staffos.dataagent;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Warehouse.Role;

/** 质量规则只引用发布模型的可见字段。比例使用百分数，最多两位小数。 */
record QualityRules(List<String> key, List<Coverage> coverage, Freshness freshness,
		BigDecimal maxRowChange, Drift drift) {
	record Coverage(String field, BigDecimal maxMissing) {}
	record Freshness(String field, Integer maxDays) {}
	record Drift(String field, BigDecimal maxChange) {}

	QualityRules {
		key = key == null ? List.of() : key;
		coverage = coverage == null ? List.of() : coverage;
	}

	private static void percent(BigDecimal value, int max) {
		if (value==null || value.signum()<0 || value.scale()>2 || value.scale()<0
			|| value.compareTo(BigDecimal.valueOf(max))>0) throw SalesPlan.invalid();
	}

	void validate(Definition d, RefreshPolicy policy) {
		var allowed = new HashSet<String>();
		d.fields().forEach(f -> allowed.add(f.key()));
		if (!key.isEmpty() && (key.size()<2 || key.size()>6 || key.size()!=new HashSet<>(key).size()
			|| !allowed.containsAll(key) || policy.uniqueField()!=null)) throw SalesPlan.invalid();
		if (coverage.size()>8) throw SalesPlan.invalid();
		var used = new HashSet<>(policy.required());
		for (var rule : coverage) {
			if (rule==null || !allowed.contains(rule.field()) || !used.add(rule.field())) throw SalesPlan.invalid();
			percent(rule.maxMissing(),100);
		}
		if (freshness!=null && (freshness.maxDays()==null || freshness.maxDays()<0 || freshness.maxDays()>3660
			|| d.fields().stream().noneMatch(f -> f.key().equals(freshness.field()) && f.role()==Role.TIME
				&& "DATE".equalsIgnoreCase(f.type())))) throw SalesPlan.invalid();
		if (maxRowChange!=null) percent(maxRowChange,10000);
		if (drift!=null) {
			if (d.fields().stream().noneMatch(f -> f.key().equals(drift.field()) && f.role()==Role.MEASURE)) throw SalesPlan.invalid();
			percent(drift.maxChange(),10000);
		}
	}
}
