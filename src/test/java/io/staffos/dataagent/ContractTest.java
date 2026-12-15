
package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.server.ResponseStatusException;
import org.yaml.snakeyaml.Yaml;

import io.staffos.dataagent.DataSettings.Mode;
import io.staffos.dataagent.DataSettings.Settings;
import io.staffos.dataagent.SalesPlan.Dimension;
import io.staffos.dataagent.SalesPlan.Metric;

class ContractTest {
	@Test
	@SuppressWarnings("unchecked")
	void publishedApiMatchesManifest() throws IOException {
		Map<String, Object> manifest;
		try (var input = getClass().getResourceAsStream("/META-INF/platform-manifest.yaml")) {
			manifest = new Yaml().load(input);
		}
		var endpoints = new HashSet<String>();
		for (var type : List.of(SalesController.class, DataController.class, MetricController.class, DialogController.class, BoardController.class,
			SpaceController.class, ReportController.class, OperationsController.class, StudyController.class, TaskController.class, WorkUpgradeController.class))
			for (var method : type.getDeclaredMethods()) {
				var get = method.getAnnotation(GetMapping.class);
				var post = method.getAnnotation(PostMapping.class);
				if (get != null) endpoints.add("GET " + get.value()[0]);
				if (post != null) endpoints.add("POST " + post.value()[0]);
			}
		var entries = new java.util.HashMap<String, String>();
		for (var menu : (List<Map<String, Object>>) manifest.get("menus")) {
			for (var permission : (List<Map<String, String>>) menu.get("permissions")) {
				String key = permission.get("method") + " " + permission.get("url");
				assertThat(entries.put(key, permission.get("code"))).isNull();
			}
		}
		assertThat(entries.entrySet()).contains(Map.entry("GET /metrics", "analytics:metric:read"), Map.entry("POST /metrics/trial", "analytics:metric:trial"), Map.entry("POST /metrics/edit", "analytics:metric:edit"),
			Map.entry("POST /metrics/suggest", "analytics:metric:suggest"), Map.entry("POST /metrics/review", "analytics:metric:publish"), Map.entry("POST /explore/verify", "analytics:explore:verify"), Map.entry("POST /explore", "analytics:explore:run"));
		assertThat(entries.entrySet()).contains(Map.entry("GET /dialog", "analytics:chat:history"), Map.entry("POST /dialog/ask", "analytics:chat:plan"),
			Map.entry("POST /dialog/rate", "analytics:run:rate"));
		assertThat(entries.entrySet()).contains(Map.entry("GET /boards", "analytics:board:read"), Map.entry("POST /boards/save", "analytics:board:edit"),
			Map.entry("POST /boards/preview", "analytics:board:preview"), Map.entry("POST /boards/render", "analytics:board:render"));
		assertThat(entries.entrySet()).contains(Map.entry("GET /spaces", "analytics:space:read"), Map.entry("POST /spaces/change", "analytics:space:manage"),
			Map.entry("POST /spaces/review", "analytics:space:approve"), Map.entry("POST /works", "analytics:work:organize"));
		assertThat(entries.entrySet()).contains(Map.entry("GET /reports", "analytics:report:read"), Map.entry("POST /reports/run", "analytics:report:run"),
			Map.entry("POST /reports/export", "analytics:report:export"), Map.entry("POST /reports/subscribe", "analytics:report:subscribe"));
		assertThat(entries.entrySet()).contains(Map.entry("GET /studies", "analytics:study:read"), Map.entry("POST /studies/run", "analytics:study:run"),
			Map.entry("POST /studies/tree", "analytics:study:tree"),
			Map.entry("POST /studies/attribute", "analytics:study:attribute"), Map.entry("POST /studies/save", "analytics:study:edit"), Map.entry("POST /data/profile", "analytics:data:profile"),
			Map.entry("GET /operations", "analytics:ops:read"), Map.entry("POST /operations/model", "analytics:model:manage"),
			Map.entry("POST /jobs", "analytics:run:submit"), Map.entry("POST /jobs/status", "analytics:run:read"),
			Map.entry("POST /jobs/cancel", "analytics:run:cancel"));
		assertThat(entries.keySet()).isEqualTo(endpoints);
		assertThat(entries).containsAllEntriesOf(Map.of("GET /catalog", "analytics:catalog:read", "POST /queries", "analytics:query:run", "POST /questions",
			"analytics:chat:ask", "POST /dashboards/sales/render", "analytics:dashboard:render", "GET /data", "analytics:data:read", "POST /data/manage",
			"analytics:data:manage", "POST /data/access", "analytics:access:manage", "POST /data/preview", "analytics:data:preview", "POST /data/publish",
			"analytics:data:publish", "POST /data/import", "analytics:data:import"));
	}

	@Test
	void demoCannotPointAtExternalDatabase() {
		assertThatThrownBy(() -> new Settings(Mode.DEMO, "jdbc:postgresql://warehouse/analysis", null, null, null, null, null, null, null, null))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new Settings(Mode.STAFFOS, null, null, null, null, null, null, null, null, null)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void noDuplicateAggregationAndNoEmptyScope() {
		var grant = new SalesScope.Grant(1L, 101L, List.of("华东"), Set.of("华东"), List.of("线上"), List.of(Metric.NET), List.of(Dimension.REGION));
		assertThatThrownBy(() -> grant.resolve(true, true, true)).isInstanceOf(ResponseStatusException.class);
		assertThatThrownBy(
			() -> new SalesScope(1, 101, List.of("华东"), List.of("线上"), List.of(Metric.NET, Metric.NET), List.of(Dimension.REGION), true, true, true))
			.isInstanceOf(ResponseStatusException.class);
	}

	@Test
	void hiddenDimensionCannotBeUsedInFiltersOrGroups() {
		var scope = new SalesScope(1, 101, List.of("华东"), List.of("线上"), List.of(Metric.NET), List.of(Dimension.REGION), true, true, true);
		assertThat(scope.visibleChannels()).isEmpty();
		assertThatThrownBy(() -> scope.check(new SalesPlan(Metric.NET, Dimension.REGION, null, "线上"))).isInstanceOf(ResponseStatusException.class);
		assertThatThrownBy(() -> scope.check(new SalesPlan(Metric.NET, Dimension.CHANNEL, null, null))).isInstanceOf(ResponseStatusException.class);
		var base = new SalesPlan(Metric.NET, Dimension.REGION, null, null);
		assertThatThrownBy(() -> base.interpret("只看线上", scope)).isInstanceOf(ResponseStatusException.class);
		assertThat(base.interpret("上周净收款", scope)).isEqualTo(base);
	}
}
