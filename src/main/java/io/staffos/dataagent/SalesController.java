
package io.staffos.dataagent;

import java.util.List;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.DataSettings.Settings;
import io.staffos.dataagent.SalesPlan.Definition;
import io.staffos.dataagent.SalesPlan.Dimension;
import io.staffos.dataagent.SalesService.Analysis;
import io.staffos.dataagent.SalesService.Snapshot;

@RestController
class SalesController {
	private static final Logger LOG = LoggerFactory.getLogger(SalesController.class);
	private final SalesService sales;
	private final StaffAccess access;
	private final QuestionPlanner planner;
	private final Settings config;

	SalesController(SalesService sales, StaffAccess access, QuestionPlanner planner, Settings config) {
		this.sales = sales;
		this.access = access;
		this.planner = planner;
		this.config = config;
	}

	record Catalog(String topic, String source, String planner, List<Definition> metrics, List<Dimension> dimensions, List<String> regions,
		List<String> channels, boolean canQuery, boolean canAsk, boolean studies, boolean boardEdit, boolean operations, boolean jobs, boolean reports,
		boolean spaces, boolean boards, boolean dialog, boolean metricsCenter, boolean dataCenter, boolean manageData, boolean manageAccess, Snapshot snapshot,
		boolean organization, List<String> actions) {
	}

	record Query(SalesPlan plan, Snapshot snapshot) {
	}

	record Question(SalesPlan plan, String question, Snapshot snapshot) {
	}

	record Filters(String region, String channel, Snapshot snapshot) {
	}

	@ModelAttribute
	void noStore(HttpServletResponse response) {
		response.setHeader("Cache-Control", "no-store");
	}

	@GetMapping("/catalog")
	Catalog catalog(HttpServletRequest request) {
		var actor = access.actor(request);
		var scope = actor.scope();
		// 销售批次不可用时工作台仍允许管理已授权的其他数据集，查询接口继续校验批次。
		var batch = "true".equals(request.getParameter("workspace")) ? null : sales.snapshot(scope);
		if (!actor.equals(access.actor(request))) throw SalesScope.denied();
		boolean explore = scope.canQuery() && actor.has("metric:read") && actor.has("explore:run");
		boolean boards = explore && actor.has("data:read") && actor.has("board:read") && actor.has("board:render");
		boolean dialog = explore && actor.has("data:read") && scope.canAsk() && actor.has("chat:history") && actor.has("chat:plan");
		return new Catalog("sales@3", config.demo() ? "demo" : "postgresql", config.endpoint() == null ? "rules" : "llm",
			scope.metrics().stream().map(m -> m.definition).toList(), scope.dimensions(), scope.visibleRegions(), scope.visibleChannels(), scope.canQuery(),
			scope.canAsk(), explore && actor.has("data:read") && actor.has("study:read") && actor.has("study:run"), boards && actor.has("board:edit"),
			actor.steward() && actor.has("ops:read"), explore && actor.has("run:submit") && actor.has("run:read"),
			explore && actor.has("data:read") && actor.has("report:read") && actor.has("report:run"), boards && actor.has("space:read"), boards, dialog,
			actor.has("metric:read") && actor.has("data:read"), actor.has("data:read"), actor.steward() && actor.has("data:manage"),
			actor.steward() && actor.has("data:read") && actor.has("access:manage"), batch, actor.org() != null,
			actor.codes().stream().filter(c -> c.startsWith("analytics:")).map(c -> c.substring(10)).sorted().toList());
	}

	@PostMapping("/queries")
	Analysis query(@RequestBody Query query, HttpServletRequest request) {
		var scope = access.current(request);
		if (!scope.canQuery()) throw SalesScope.denied();
		return execute(request, scope, query.plan(), query.snapshot(), null);
	}

	@PostMapping("/questions")
	Analysis ask(@RequestBody Question query, HttpServletRequest request) {
		var scope = access.current(request);
		if (!scope.canAsk()) throw SalesScope.denied();
		if (query.question() == null) throw SalesPlan.invalid();
		return execute(request, scope, query.plan(), query.snapshot(), query.question());
	}

	@PostMapping("/dashboards/sales/render")
	Analysis render(@RequestBody Filters filters, HttpServletRequest request) {
		var scope = access.current(request);
		if (!scope.canRender()) throw SalesScope.denied();
		var plan = new SalesPlan(scope.metrics().get(0), scope.dimensions().get(0), filters.region(), filters.channel());
		return execute(request, scope, plan, filters.snapshot(), null);
	}

	private Analysis execute(HttpServletRequest request, SalesScope scope, SalesPlan plan, Snapshot requested, String question) {
		scope.check(plan);
		var batch = sales.snapshot(scope);
		if (requested != null && !batch.equals(requested)) throw new ResponseStatusException(HttpStatus.CONFLICT);
		if (question != null) {
			plan = planner.plan(scope, plan, question);
			access.confirm(request, scope);
		}
		var result = sales.query(scope, plan, batch);
		access.confirm(request, scope);
		LOG.info("销售分析完成 tenant={} user={} metric={} version={} grouping={} rows={} question={}", scope.tenantId(), scope.userId(), plan.metric(),
			result.metric().version(), plan.groupBy(), result.rows().size(), question != null);
		return result;
	}

	@ExceptionHandler({ DataAccessException.class, ArithmeticException.class })
	ResponseEntity<Void> unavailable() {
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
	}
}
