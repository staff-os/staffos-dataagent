
package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.StaffAccess.Actor;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AnalysisTaskTest {
	@Autowired
	Metadata meta;
	@Autowired
	AnalysisRuns tasks;
	@Autowired
	Explorer explorer;
	@Autowired
	Reports reports;
	@Autowired
	Clock clock;

	private final LocalDate end = LocalDate.of(2026, 12, 14);

	private Actor actor(long tenant, long uid) {
		var seed = SalesScope.demo("华东,华北");
		var scope = new SalesScope(tenant, uid, seed.regions(), seed.channels(), seed.metrics(), seed.dimensions(), true, true, true);
		return new Actor(scope, null,
			Set.of("analytics:data:read", "analytics:data:manage", "analytics:metric:read", "analytics:study:read", "analytics:study:run",
				"analytics:task:read", "analytics:task:run", "analytics:task:cancel", "analytics:explore:run", "analytics:report:read", "analytics:report:run",
				"analytics:report:subscribe"),
			List.of(), true);
	}

	private Explorer.Query query(Map<String, String> filters) {
		return new Explorer.Query("NET@2", List.of("region"), filters, "posted_day", end.minusDays(7), end, Explorer.Compare.PREVIOUS);
	}

	@Test
	void modelBudgetIsIndependentOfQueriesAndSettledOnce() {
		var user = actor(1, 233);
		var budget = new ModelBudget(meta, clock, 100);
		String id = budget.reserve(user.scope(), 100);
		assertThat(budget.balance(user.scope()).pending()).isEqualTo(100);
		assertThatThrownBy(() -> budget.reserve(user.scope(), 1)).isInstanceOf(ResponseStatusException.class);
		assertThat(explorer.run(user, query(Map.of())).total().value()).isEqualByComparingTo("80000000");
		budget.settle(user.scope(), id, 70);
		budget.settle(user.scope(), id, 30);
		assertThat(budget.balance(user.scope()).spent()).isEqualTo(70);
		assertThat(budget.balance(actor(2, 233).scope()).spent()).isZero();
		assertThat(budget.balance(user.scope()).pending()).isZero();
	}

	@Test
	void cancelledAndEmptyAreDifferent() {
		var user = actor(1, 234);
		var input = new AnalysisRuns.Input(UUID.randomUUID().toString(), null, query(Map.of()), "BAR", null, false);
		var answer = tasks.run(user, input, () -> tasks.cancel(user, input.id()));
		assertThat(answer.node().state()).isEqualTo("CANCELLED");
		assertThat(answer.analysis()).isNull();
		assertThat(QueryControl.ACTIVE.get()).isNull();
		var empty = new AnalysisRuns.Input(UUID.randomUUID().toString(), null, query(Map.of("region", "华北", "channel", "线上")), "TABLE", null, false);
		assertThat(tasks.run(user, empty, () -> {
		}).node().state()).isEqualTo("EMPTY");
		assertThat(tasks.list(actor(1, 235))).isEmpty();
		assertThat(tasks.list(actor(2, 234))).isEmpty();
	}

	@Test
	void oneReminderEvenAfterRepeatedConfirmation() {
		var user = actor(1, 236);
		var template = new Reports.Template("周报", "NET@2", "channel", "posted_day", Reports.Cycle.WEEK, 20, Map.of("region", "华东", "channel", "线上"));
		var update = new Reports.Update(null, 0, new Reports.Subscription(template, true, 9), UUID.randomUUID().toString(), false);
		var first = reports.subscribe(user, update);
		assertThat(reports.subscribe(user, update)).isEqualTo(first);
		meta.deliver(end, 10);
		meta.deliver(end, 11);
		assertThat(reports.directory(user).notices().stream().filter(n -> n.due().equals(end))).hasSize(1);
		assertThat(reports.run(user, new Reports.Input(null, first.id(), end)).result().total().value()).isEqualByComparingTo("25000000");
		meta.deliver(end.plusWeeks(1), 11);
		assertThatThrownBy(() -> reports.run(user, new Reports.Input(null, first.id(), end.plusWeeks(1)))).isInstanceOf(ResponseStatusException.class);
		reports.subscribe(user, new Reports.Update(first.id(), 1, null, null, true));
		assertThat(reports.directory(user).notices()).isEmpty();
	}
}
