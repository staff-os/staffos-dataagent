package io.staffos.dataagent;

import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.Base64;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.DataSettings.Settings;
import io.staffos.dataagent.SalesPlan.Dimension;
import io.staffos.dataagent.SalesPlan.Metric;
import tools.jackson.databind.ObjectMapper;

@Service
class SalesService {
	private static final String BATCH = """
		SELECT batch_id FROM sales_batch_v WHERE tenant_id=:tenant AND complete=TRUE
		AND start_day=:start AND end_exclusive=:end LIMIT 2
		""";
	private static final String SQL = """
		SELECT %s AS bucket,
		          COUNT(CASE WHEN amount_cents IS NULL OR amount_cents<=0 THEN 1 END) AS invalid_count,
		    SUM(CASE WHEN posted_day < :split AND kind='PAY' THEN amount_cents ELSE 0 END) AS prev_paid,
		    SUM(CASE WHEN posted_day < :split AND kind='REFUND' THEN amount_cents ELSE 0 END) AS prev_refund,
		    SUM(CASE WHEN posted_day >= :split AND kind='PAY' THEN amount_cents ELSE 0 END) AS paid,
		    SUM(CASE WHEN posted_day >= :split AND kind='REFUND' THEN amount_cents ELSE 0 END) AS refund
		FROM sales_event_v
		WHERE tenant_id=:tenant AND batch_id=:batch AND state='SUCCESS' AND kind IN ('PAY','REFUND')
		    AND region IN (:regions) AND channel IN (:channels)
		    AND posted_day >= :start AND posted_day < :end
		GROUP BY %s ORDER BY bucket
		""";

	private final NamedParameterJdbcTemplate jdbc;
	private final Clock clock;
	private final Settings config;
	private final ObjectMapper mapper;
	private final byte[] secret = new byte[32];

	SalesService(NamedParameterJdbcTemplate jdbc, Clock clock, Settings config, ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.clock = clock;
		this.config = config;
		this.mapper = mapper;
		new SecureRandom().nextBytes(secret);
	}

	record Snapshot(String batch, String context, LocalDate previousStart, LocalDate currentStart, LocalDate endExclusive) {
	}

	record Row(String label, Map<Metric, Long> previous, Map<Metric, Long> current, long delta) {
	}

	record Analysis(SalesPlan plan, Snapshot snapshot, SalesPlan.Definition metric, List<Row> rows, Row total) {
	}

	// 标记仅用来发现两轮之间的账号或授权变化，不能用来授予权限。
	private String context(SalesScope scope) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret, "HmacSHA256"));
			return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(mapper.writeValueAsBytes(scope)));
		} catch (java.security.GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}

	Snapshot snapshot(SalesScope scope) {
		LocalDate end = config.demo() ? LocalDate.of(2026, 12, 14) : LocalDate.now(clock).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
		var ids = jdbc.queryForList(BATCH, Map.of("tenant", scope.tenantId(), "start", end.minusWeeks(2), "end", end), String.class);
		if (ids.size() != 1 || ids.get(0) == null || ids.get(0).isBlank()) throw new ResponseStatusException(HttpStatus.CONFLICT, "DATA_NOT_READY");
		return new Snapshot(ids.get(0), context(scope), end.minusWeeks(2), end.minusWeeks(1), end);
	}

	Analysis query(SalesScope scope, SalesPlan plan, Snapshot batch) {
		scope.check(plan);
		String column = plan.groupBy() == Dimension.REGION ? "region" : "channel";
		var params = Map.of("tenant", scope.tenantId(), "batch", batch.batch(), "regions", plan.region() == null ? scope.regions() : List.of(plan.region()),
			"channels", plan.channel() == null ? scope.channels() : List.of(plan.channel()), "start", batch.previousStart(), "split", batch.currentStart(),
			"end", batch.endExclusive());
		var rows = jdbc.query(SQL.formatted(column, column), params, (rs, i) -> {
			if (rs.getLong("invalid_count") != 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "DATA_NOT_READY");
			return row(rs.getString("bucket"), plan.metric(), amounts(rs, "prev_", scope), amounts(rs, "", scope));
		});
		if (!batch.equals(snapshot(scope))) throw new ResponseStatusException(HttpStatus.CONFLICT, "DATA_NOT_READY");
		if (rows.isEmpty()) return new Analysis(plan, batch, plan.metric().definition, rows, null);
		var previous = new EnumMap<Metric, Long>(Metric.class);
		var current = new EnumMap<Metric, Long>(Metric.class);
		for (Row row : rows) {
			for (Metric metric : scope.metrics()) {
				previous.merge(metric, row.previous().get(metric), Math::addExact);
				current.merge(metric, row.current().get(metric), Math::addExact);
			}
		}
		return new Analysis(plan, batch, plan.metric().definition, rows, row("合计", plan.metric(), previous, current));
	}

	private static Map<Metric, Long> amounts(ResultSet rs, String prefix, SalesScope scope) throws SQLException {
		long paid = rs.getBigDecimal(prefix + "paid").longValueExact();
		long refund = rs.getBigDecimal(prefix + "refund").longValueExact();
		var visible = new EnumMap<Metric, Long>(Metric.class);
		for (Metric metric : scope.metrics())
			visible.put(metric, metric.calculate(paid, refund));
		return visible;
	}

	private static Row row(String label, Metric metric, Map<Metric, Long> previous, Map<Metric, Long> current) {
		long delta = Math.subtractExact(current.get(metric), previous.get(metric));
		// 超过浏览器精确整数范围时拒绝展示，避免四舍五入改变对账结果。
		if (!safe(delta) || !previous.values().stream().allMatch(SalesService::safe) || !current.values().stream().allMatch(SalesService::safe))
			throw new ArithmeticException();
		return new Row(label, previous, current, delta);
	}

	private static boolean safe(long n) {
		return n >= -9007199254740991L && n <= 9007199254740991L;
	}
}
