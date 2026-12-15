
package io.staffos.dataagent;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Explorer.Query;
import io.staffos.dataagent.StaffAccess.Actor;
import tools.jackson.databind.ObjectMapper;

@Service
class AnalysisRuns {
	record Input(String id, String parent, Query query, String chart, String batch, Boolean clarify) {
	}

	record Node(String id, String task, String parent, Query query, String chart, String state, String batch, String rating, Instant changed) {
	}

	record Output(Node node, Diagnosis.Analysis analysis) {
	}

	record Key(long tenant, long user, String id) {
	}

	private final JdbcTemplate jdbc;
	private final ObjectMapper mapper;
	private final Explorer explorer;
	private final Diagnosis diagnosis;
	private final ConcurrentHashMap<Key, QueryControl> active = new ConcurrentHashMap<>();

	AnalysisRuns(Metadata meta, ObjectMapper mapper, Explorer explorer, Diagnosis diagnosis) {
		this.jdbc = meta.operations();
		this.mapper = mapper;
		this.explorer = explorer;
		this.diagnosis = diagnosis;
		jdbc.update("UPDATE bi_analysis_run SET state='INTERRUPTED' WHERE state='RUNNING'");
	}

	private void check(Actor a) {
		a.require("data:read");
		a.require("study:read");
		a.require("study:run");
		a.require("task:read");
	}

	private Node read(ResultSet rs, int index) throws SQLException {
		return new Node(rs.getString("run_id"), rs.getString("task_id"), rs.getString("parent_id"), mapper.readValue(rs.getString("plan"), Query.class),
			rs.getString("chart"), rs.getString("state"), rs.getString("batch"), rs.getString("rating"), rs.getTimestamp("changed_at").toInstant());
	}

	private Node get(Actor a, String id) {
		var node = jdbc.query("SELECT * FROM bi_analysis_run WHERE tenant_id=? AND user_id=? AND run_id=?", this::read, a.tenant(), a.uid(), id).stream()
			.findFirst().orElseThrow(SalesScope::denied);
		explorer.validate(a, node.query());
		return node;
	}

	List<Node> list(Actor a) {
		check(a);
		var allowed = explorer.visibleQueries(a);
		var nodes = jdbc
			.query("SELECT * FROM bi_analysis_run WHERE tenant_id=? AND user_id=? ORDER BY changed_at DESC LIMIT 100", this::read, a.tenant(), a.uid()).stream()
			.filter(node -> allowed.test(node.query())).toList();
		if (nodes.stream().noneMatch(n -> "WAITING".equals(n.state()))) return nodes;
		var ready = explorer.readyForRetry(a);
		return nodes.stream()
			.map(n -> "WAITING".equals(n.state()) && ready.test(n.query())
				? new Node(n.id(), n.task(), n.parent(), n.query(), n.chart(), "AVAILABLE", n.batch(), n.rating(), n.changed())
				: n)
			.toList();
	}

	record Rating(String id, String category) {
	}

	boolean rate(Actor a, Rating rating) {
		check(a);
		a.require("task:feedback");
		if (rating.category() == null || !Set.of("正确", "口径", "条件", "质量", "权限", "性能").contains(rating.category())) throw SalesPlan.invalid();
		get(a, rating.id());
		jdbc.update("UPDATE bi_analysis_run SET rating=? WHERE tenant_id=? AND user_id=? AND run_id=?", rating.category(), a.tenant(), a.uid(), rating.id());
		return true;
	}

	void cancel(Actor a, String id) {
		check(a);
		a.require("task:cancel");
		var control = active.get(new Key(a.tenant(), a.uid(), id));
		if (control != null) control.cancel();
	}

	private void finish(Key key, String state, String batch) {
		jdbc.update("UPDATE bi_analysis_run SET state=?,batch=?,changed_at=CURRENT_TIMESTAMP WHERE tenant_id=? AND user_id=? AND run_id=?", state, batch,
			key.tenant(), key.user(), key.id());
	}

	Output run(Actor a, Input input, Runnable verify) {
		check(a);
		a.require("task:run");
		if (input.id() == null || !input.id().matches("[a-f0-9-]{36}") || input.query() == null || input.chart() == null
			|| !Set.of("BAR", "LINE", "TABLE").contains(input.chart())) throw SalesPlan.invalid();
		if (input.batch() != null && input.batch().length() > 128) throw SalesPlan.invalid();
		explorer.validate(a, input.query());
		var parent = input.parent() == null ? null : get(a, input.parent());
		var expected = parent != null && parent.batch() != null ? parent.batch() : input.batch();
		var key = new Key(a.tenant(), a.uid(), input.id());
		var task = parent == null ? UUID.randomUUID().toString() : parent.task();
		var state = Boolean.TRUE.equals(input.clarify()) ? "CLARIFY" : "RUNNING";
		int count = jdbc.update("""
			INSERT INTO bi_analysis_run(tenant_id,user_id,run_id,task_id,parent_id,plan,chart,state)
			VALUES(?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
			""", a.tenant(), a.uid(), input.id(), task, input.parent(), mapper.writeValueAsString(input.query()), input.chart(), state);
		if (count == 0) {
			var existing = get(a, input.id());
			if (("CLARIFY".equals(existing.state()) != Boolean.TRUE.equals(input.clarify())) || !existing.query().equals(input.query())
				|| !java.util.Objects.equals(existing.parent(), input.parent()) || !existing.chart().equals(input.chart())) throw Metadata.conflict();
			// 重复提交只返回回执，不能重用第一次执行的业务数据。
			return new Output(existing, null);
		}
		if (Boolean.TRUE.equals(input.clarify())) {
			finish(key, "CLARIFY", expected);
			return new Output(get(a, input.id()), null);
		}
		var control = new QueryControl();
		active.put(key, control);
		QueryControl.ACTIVE.set(control);
		try {
			verify.run();
			var result = diagnosis.run(a, input.query());
			verify.run();
			if (control.cancelled()) throw new java.util.concurrent.CancellationException();
			var batch = result.result().batch();
			if (expected != null && !expected.equals(batch)) {
				finish(key, "CHANGED", batch);
				return new Output(get(a, input.id()), null);
			}
			finish(key, result.result().total().value() == null ? "EMPTY" : "READY", batch);
			return new Output(get(a, input.id()), result);
		} catch (RuntimeException ex) {
			if (control.cancelled()) {
				finish(key, "CANCELLED", null);
				return new Output(get(a, input.id()), null);
			}
			if (ex instanceof ResponseStatusException status && status.getStatusCode().equals(HttpStatus.CONFLICT)) {
				finish(key, "WAITING", expected);
				return new Output(get(a, input.id()), null);
			}
			finish(key, "FAILED", null);
			throw ex;
		} finally {
			active.remove(key);
			QueryControl.ACTIVE.remove();
		}
	}
}
