package io.staffos.dataagent;

import java.util.List;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.DataSettings.Settings;
import io.staffos.dataagent.SalesPlan.Metric;
import io.staffos.dataagent.SalesService.Row;

@RestController
class ServiceController {
	private final Settings config;
	private final StaffAccess access;
	private final SalesService sales;
	private final QuestionPlanner planner;

	ServiceController(Settings config, StaffAccess access, SalesService sales, QuestionPlanner planner) {
		this.config = config;
		this.access = access;
		this.sales = sales;
		this.planner = planner;
	}

	@GetMapping("/healthz")
	String health() {
		return "ok";
	}

	@GetMapping(value = "/.well-known/staffos-manifest.yaml", produces = "application/yaml")
	ClassPathResource manifest() {
		if (config.demo()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
		return new ClassPathResource("META-INF/platform-manifest.yaml");
	}

	record LegacyQuery(SalesPlan plan, String question) {
	}

	record Amount(long paid, long refund) {
	}

	record DemoRow(String label, Amount previous, Amount current, long delta) {
		static DemoRow from(Row row) {
			if (row == null) return null;
			return new DemoRow(row.label(), new Amount(row.previous().get(Metric.PAID), row.previous().get(Metric.REFUND)),
				new Amount(row.current().get(Metric.PAID), row.current().get(Metric.REFUND)), row.delta());
		}
	}

	record Demo(SalesPlan plan, List<String> regions, java.time.LocalDate previousStart, java.time.LocalDate currentStart, java.time.LocalDate endExclusive,
		List<DemoRow> rows, DemoRow total) {
	}

	// 兼容旧演示页面；接入模式下不可用。
	@PostMapping("/api/analytics/demo/query")
	Demo demo(@RequestBody LegacyQuery query, HttpServletRequest request) {
		if (!config.demo()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
		var scope = access.current(request);
		scope.check(query.plan());
		var plan = query.question() == null ? query.plan() : planner.plan(scope, query.plan(), query.question());
		var batch = sales.snapshot(scope);
		var result = sales.query(scope, plan, batch);
		return new Demo(plan, scope.regions(), batch.previousStart(), batch.currentStart(), batch.endExclusive(),
			result.rows().stream().map(DemoRow::from).toList(), DemoRow.from(result.total()));
	}
}
