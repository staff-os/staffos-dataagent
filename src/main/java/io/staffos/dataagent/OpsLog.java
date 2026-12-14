package io.staffos.dataagent;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.staffos.dataagent.StaffAccess.Actor;

@Component
class OpsLog extends OncePerRequestFilter {
	private static final Logger LOG = LoggerFactory.getLogger(OpsLog.class);
	private final JdbcTemplate jdbc;

	OpsLog(Metadata meta) {
		jdbc = meta.operations();
	}

	record Event(long user, String category, String operation, String outcome, long elapsed, long units, Instant recordedAt) {
	}

	void append(long tenant, long user, String category, String operation, String outcome, long since, long units) {
		long elapsed = (System.nanoTime() - since) / 1_000_000;
		try {
			jdbc.update("INSERT INTO bi_event(tenant_id,user_id,category,operation,outcome,elapsed_ms,units) VALUES(?,?,?,?,?,?,?)",
				tenant, user, category, operation.substring(0, Math.min(120, operation.length())), outcome, elapsed, units);
		} catch (org.springframework.dao.DataAccessException e) {
			LOG.error("审计记录写入失败 category={} tenant={}", category, tenant);
		}
		if (elapsed > 5000 || outcome.startsWith("5") || "FAILED".equals(outcome))
			LOG.warn("运行告警 tenant={} user={} category={} outcome={} ms={}", tenant, user, category, outcome, elapsed);
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
		long start = System.nanoTime();
		boolean failed = true;
		try {
			chain.doFilter(request, response);
			failed = false;
		} finally {
			if (request.getAttribute(Actor.class.getName()) instanceof Actor actor) {
				var route = request.getAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
				append(actor.tenant(), actor.uid(), "API", request.getMethod() + " " + (route == null ? "unknown" : route),
					failed ? "500" : Integer.toString(response.getStatus()), start, 0);
			}
		}
	}

	List<Event> recent(long tenant) {
		return jdbc.query("SELECT * FROM bi_event WHERE tenant_id=? ORDER BY recorded_at DESC LIMIT 80", (rs, i) ->
			new Event(rs.getLong("user_id"), rs.getString("category"), rs.getString("operation"), rs.getString("outcome"),
				rs.getLong("elapsed_ms"), rs.getLong("units"), rs.getTimestamp("recorded_at").toInstant()), tenant);
	}

	Map<String, Object> totals(long tenant) {
		return jdbc.queryForMap("""
			SELECT COUNT(*) AS "events",
			  COALESCE(SUM(CASE WHEN outcome LIKE '5%' OR outcome='FAILED' THEN 1 ELSE 0 END),0) AS "errors",
			  COALESCE(SUM(CASE WHEN elapsed_ms>5000 THEN 1 ELSE 0 END),0) AS "slow",
			  COALESCE(SUM(CASE WHEN category='MODEL' THEN 1 ELSE 0 END),0) AS "calls",
			  COALESCE(SUM(units),0) AS "tokens"
			FROM bi_event WHERE tenant_id=? AND recorded_at>=?
			""", tenant, java.sql.Timestamp.from(Instant.now().minus(24, ChronoUnit.HOURS)));
	}
}
