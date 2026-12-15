
package io.staffos.dataagent;

import java.time.Clock;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

@Service
class ModelBudget {
	record Balance(long limit, long spent, long pending, LocalDate resets) {
	}

	private final Metadata meta;
	private final Clock clock;
	private final long limit;

	ModelBudget(Metadata meta, Clock clock, @Value("${dataagent.monthly.tokens:1000000}") long limit) {
		this.meta = meta;
		this.clock = clock;
		this.limit = limit;
	}

	private LocalDate period() {
		return LocalDate.now(clock).withDayOfMonth(1);
	}

	Balance balance(SalesScope scope) {
		return balance(scope, period());
	}

	private Balance balance(SalesScope scope, LocalDate period) {
		return meta.operations().queryForObject("""
			SELECT COALESCE(SUM(tokens),0), COALESCE(SUM(CASE WHEN tokens IS NULL THEN reserved ELSE 0 END),0)
			FROM bi_model_usage WHERE tenant_id=? AND user_id=? AND period_start=?
			""", (r, i) -> new Balance(limit, r.getLong(1), r.getLong(2), period.plusMonths(1)), scope.tenantId(), scope.userId(), period);
	}

	String reserve(SalesScope scope, long units) {
		String header = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
			? attributes.getRequest().getHeader("Idempotency-Key")
			: null;
		String id = header == null ? UUID.randomUUID().toString() : header;
		if (!id.matches("[a-zA-Z0-9_-]{8,64}")) throw SalesPlan.invalid();
		return meta.atomic(() -> {
			meta.lockCatalog(scope.tenantId());
			var period = period();
			var balance = balance(scope, period);
			if (units > limit - balance.spent() - balance.pending()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
			int rows = meta.operations().update("""
				INSERT INTO bi_model_usage(tenant_id,user_id,request_id,period_start,reserved)
				VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING
				""", scope.tenantId(), scope.userId(), id, period, units);
			if (rows == 0) throw Metadata.conflict();
			return id;
		});
	}

	void settle(SalesScope scope, String id, long tokens) {
		if (tokens <= 0) return;
		meta.operations().update("UPDATE bi_model_usage SET tokens=? WHERE tenant_id=? AND user_id=? AND request_id=? AND tokens IS NULL", tokens,
			scope.tenantId(), scope.userId(), id);
	}
}
