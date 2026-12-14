package io.staffos.dataagent;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.SalesPlan.Dimension;
import io.staffos.dataagent.SalesPlan.Metric;

record SalesScope(long tenantId, long userId, List<String> regions, List<String> channels,
				  List<Metric> metrics, List<Dimension> dimensions, boolean canQuery, boolean canRender, boolean canAsk) {

	record Grant(Long tenantId, Long userId, List<String> regions, Set<String> deniedRegions,
				 List<String> channels, List<Metric> metrics, List<Dimension> dimensions) {
		SalesScope resolve(boolean canQuery, boolean canRender, boolean canAsk) {
			List<String> effective = regions.stream().filter(r -> deniedRegions == null || !deniedRegions.contains(r)).distinct().toList();
			return new SalesScope(tenantId, userId, effective, channels, metrics, dimensions, canQuery, canRender, canAsk);
		}
	}

	SalesScope {
		if (!labelsValid(regions) || !labelsValid(channels) || metrics == null || dimensions == null
			|| !unique(metrics) || !unique(dimensions)) {
			throw denied();
		}
		channels = List.copyOf(channels);
		regions = List.copyOf(regions);
		metrics = List.copyOf(metrics);
		dimensions = List.copyOf(dimensions);
	}

	private static boolean unique(List<?> values) {
		return !values.isEmpty() && values.stream().noneMatch(java.util.Objects::isNull) && values.stream().distinct().count() == values.size();
	}

	private static boolean labelsValid(List<String> labels) {
		return labels != null && unique(labels) && labels.size() <= 50
			&& labels.stream().allMatch(s -> s != null && !s.isBlank() && s.length() <= 48);
	}

	static SalesScope demo(String regions) {
		return new SalesScope(1, 0, Arrays.stream(regions.split(",")).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList(),
			List.of("线上", "线下"), List.of(Metric.values()), List.of(Dimension.values()), true, true, true);
	}

	void check(SalesPlan plan) {
		if (plan == null || plan.metric() == null || plan.groupBy() == null) throw SalesPlan.invalid();
		if (!metrics.contains(plan.metric()) || !dimensions.contains(plan.groupBy())
			|| plan.region() != null && (!dimensions.contains(Dimension.REGION) || !regions.contains(plan.region()))
			|| plan.channel() != null && (!dimensions.contains(Dimension.CHANNEL) || !channels.contains(plan.channel()))) {
			throw denied();
		}
	}

	List<String> visibleRegions() {
		return dimensions.contains(Dimension.REGION) ? regions : List.of();
	}

	List<String> visibleChannels() {
		return dimensions.contains(Dimension.CHANNEL) ? channels : List.of();
	}

	static ResponseStatusException denied() {
		return new ResponseStatusException(HttpStatus.FORBIDDEN, "没有访问权限");
	}
}
