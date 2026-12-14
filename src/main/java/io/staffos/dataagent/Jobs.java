package io.staffos.dataagent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import jakarta.annotation.PreDestroy;
import io.staffos.dataagent.StaffAccess.Actor;

@Service
class Jobs {
	record Id(String id) {
	}
	record Status(String id, String state, Explorer.Result result, long elapsedMs, boolean cancellable) {
	}
	private static final class Task {
		final Actor owner;
		final String id = UUID.randomUUID().toString();
		final long started = System.nanoTime();
		final QueryControl control = new QueryControl();
		volatile String state = "QUEUED";
		volatile Explorer.Result result;
		volatile long elapsed;
		volatile Future<?> future;

		Task(Actor owner) {
			this.owner = owner;
		}

		boolean running() {
			return "QUEUED".equals(state) || "RUNNING".equals(state);
		}
	}

	private final ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32));
	private final Map<String, Task> tasks = new ConcurrentHashMap<>();
	private final Explorer explorer;
	private final Semantics semantics;
	private final SalesService sales;
	private final OpsLog audit;
	private final JdbcTemplate jdbc;

	Jobs(Explorer explorer, Semantics semantics, SalesService sales, OpsLog audit, Metadata meta) {
		this.explorer = explorer;
		this.semantics = semantics;
		this.sales = sales;
		this.audit = audit;
		this.jdbc = meta.operations();
		// 单实例进程重启后不能继承上次会话和进程内队列。
		jdbc.update("UPDATE bi_task SET state='INTERRUPTED',changed_at=CURRENT_TIMESTAMP WHERE state IN ('QUEUED','RUNNING')");
	}

	private static ResponseStatusException busy() {
		return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
	}

	synchronized Id submit(Actor actor, Explorer.Query plan, Runnable recheck) {
		actor.require("run:submit");
		actor.require("run:read");
		actor.require("explore:run");
		if (!actor.scope().canQuery() || tasks.size() >= 256 || tasks.values().stream()
			.filter(t -> t.owner.uid() == actor.uid() && t.owner.tenant() == actor.tenant() && t.running()).count() >= 2) throw busy();
		semantics.active(actor, plan.metric());
		var t = new Task(actor);
		jdbc.update("INSERT INTO bi_task(task_id,tenant_id,user_id,state) VALUES(?,?,?,?)", t.id, actor.tenant(), actor.uid(), t.state);
		tasks.put(t.id, t);
		try {
			t.future = pool.submit(() -> execute(t, plan, recheck));
		} catch (RejectedExecutionException e) {
			update(t, "REJECTED", null);
			tasks.remove(t.id);
			throw busy();
		}
		return new Id(t.id);
	}

	private void execute(Task t, Explorer.Query plan, Runnable check) {
		try {
			if (!update(t, "RUNNING", null)) return;
			check.run();
			QueryControl.ACTIVE.set(t.control);
			var result = explorer.run(t.owner, plan);
			check.run();
			update(t, "DONE", result);
		} catch (RuntimeException e) {
			update(t, e instanceof ResponseStatusException ex && ex.getStatusCode().is4xxClientError() ? "DENIED" : "FAILED", null);
		} finally {
			QueryControl.ACTIVE.remove();
		}
	}

	private boolean update(Task t, String state, Explorer.Result result) {
		synchronized (t) {
			if (!t.running()) return false;
			jdbc.update("UPDATE bi_task SET state=?,changed_at=CURRENT_TIMESTAMP WHERE task_id=?", state, t.id);
			t.result = result;
			t.elapsed = (System.nanoTime() - t.started) / 1_000_000;
			t.state = state;
			if (!t.running()) audit.append(t.owner.tenant(), t.owner.uid(), "TASK", t.id, state, t.started, 0);
			return true;
		}
	}

	Status status(Actor actor, Id id, boolean cancel) {
		actor.require("run:read");
		if (id.id() == null || id.id().length() > 40) throw SalesPlan.invalid();
		Task t = tasks.get(id.id());
		if (t == null) {
			var states = jdbc.queryForList("SELECT state FROM bi_task WHERE task_id=? AND tenant_id=? AND user_id=?", String.class, id.id(), actor.tenant(), actor.uid());
			if (states.isEmpty()) throw SalesScope.denied();
			return new Status(id.id(), "DONE".equals(states.get(0)) ? "EXPIRED" : states.get(0), null, 0, false);
		}
		if (!actor.equals(t.owner)) throw SalesScope.denied();
		if (cancel) {
			actor.require("run:cancel");
			stop(t);
		}
		synchronized (t) {
			if (t.result != null) {
				semantics.active(actor, t.result.query().metric());
				if (t.result.batch() != null && !t.result.batch().equals(sales.snapshot(actor.scope()).batch())) throw Metadata.conflict();
			}
			return new Status(t.id, t.state, t.result, t.running() ? (System.nanoTime() - t.started) / 1_000_000 : t.elapsed, actor.has("run:cancel") && t.running());
		}
	}

	private void stop(Task task) {
		if (update(task, "CANCELLED", null)) {
			task.control.cancel();
			if (task.future != null) task.future.cancel(true);
			pool.purge();
		}
	}

	@Scheduled(fixedDelay = 30000)
	void cleanup() {
		for (var t : tasks.values()) {
			if (System.nanoTime() - t.started < TimeUnit.MINUTES.toNanos(5)) continue;
			stop(t);
			tasks.remove(t.id);
		}
	}

	Map<String, Integer> stats() {
		return Map.of("running", pool.getActiveCount(), "waiting", pool.getQueue().size(), "capacity", 32);
	}

	@PreDestroy
	void shutdown() {
		tasks.values().forEach(this::stop);
		pool.shutdownNow();
	}
}
