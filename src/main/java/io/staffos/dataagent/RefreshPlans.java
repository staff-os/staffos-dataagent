package io.staffos.dataagent;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Materializations.Request;
import io.staffos.dataagent.Materializations.State;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;

@Service
class RefreshPlans {
	private static final String POLICY = "mart-policy";
	private static final String LOG = "mart-run";
	private final Metadata meta;
	private final Datasets datasets;
	private final Clock clock;
	private final Map<String, Lease> active = new ConcurrentHashMap<>();
	private final Object[] locks = new Object[64];

	record Run(Instant at, boolean automatic, boolean success, String message, String batch, Long loaded,
		QualityReport quality, QualityReport.Basis accepted) {}
	record Info(int revision, RefreshPolicy policy, Instant next, boolean running, List<Run> runs, Datasets.ServiceBatch service) {}
	record Lease(Actor actor, Request command, Runnable authorize, Instant next, int minutes, AtomicBoolean running) {}

	RefreshPlans(Metadata meta, Datasets datasets, Clock clock) {
		this.meta = meta;
		this.datasets = datasets;
		this.clock = clock;
		java.util.Arrays.setAll(locks, i -> new Object());
	}

	private Object lock(String key) {
		return locks[Math.floorMod(key.hashCode(), locks.length)];
	}

	private Asset<RefreshPolicy> policy(Actor actor, String key) {
		return meta.find(actor.tenant(), POLICY, key, RefreshPolicy.class)
			.orElseGet(() -> new Asset<>(key, 0, actor.uid(), RefreshPolicy.DEFAULT));
	}

	private QualityReport.Basis baseline(Actor actor, String key) {
		return meta.find(actor.tenant(),LOG,key,Run.class).map(Asset::body).map(Run::accepted).orElse(null);
	}

	private Info info(Actor actor, String key, Asset<RefreshPolicy> row, Request c) {
		var lease = active.get(key);
		return new Info(row.revision(), row.body(), lease == null ? null : lease.next(),
			lease != null && lease.running().get(), meta.changes(actor.tenant(), LOG, key, Run.class).stream()
				.map(Metadata.Change::body).toList(), datasets.serviceBatch(actor,c));
	}

	Object manage(Actor actor, Request c, Runnable authorize) {
		var key = datasets.partition(actor, c);
		String action = c.action();
		if (action == null) throw SalesPlan.invalid();
		if ("settings".equals(action)) return info(actor, key, policy(actor, key),c);
		if ("savePolicy".equals(action) || "resume".equals(action)) {
			synchronized (lock(key)) {
				var row = policy(actor, key);
				if (c.revision() == null || row.revision() != c.revision()) throw Metadata.conflict();
				var value = "resume".equals(action) ? row.body() : c.policy();
				if (value == null) throw SalesPlan.invalid();
				value.validate(actor, datasets.published(actor, c.id(), c.version()));
				authorize.run();
				if (value.minutes() > 0 && !active.containsKey(key) && active.size() >= 128) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
				if ("savePolicy".equals(action)) row = meta.save(actor, POLICY, key, row.revision(), value);
				if (value.minutes() == 0) active.remove(key);
				else {
					var run = new Request(value.dateField() == null ? "refresh" : "incremental", c.id(), c.version(), row.revision(), null);
					active.put(key, new Lease(actor, run, authorize, next(value), value.minutes(), new AtomicBoolean()));
				}
				return info(actor, key, row,c);
			}
		}
		if ("checkQuality".equals(action)) {
			actor.require("data:profile");
			synchronized (lock(key)) {
				if (c.policy()==null || c.revision()==null) throw SalesPlan.invalid();
				if (c.revision()!=policy(actor,key).revision()) throw Metadata.conflict();
				c.policy().validate(actor,datasets.published(actor,c.id(),c.version()));
				authorize.run();
				return datasets.accelerate(actor,c,key,c.policy(),baseline(actor,key),authorize).quality();
			}
		}
		if ("status".equals(action) || "clear".equals(action)) {
			synchronized (lock(key)) {
				if ("clear".equals(action) && active.containsKey(key)) throw Metadata.conflict();
				return datasets.accelerate(actor, c, key, RefreshPolicy.DEFAULT, null, authorize);
			}
		}
		if (!"incremental".equals(action) && !"refresh".equals(action)) throw SalesPlan.invalid();
		return execute(actor, key, c, authorize, null);
	}

	private State execute(Actor actor, String key, Request command, Runnable authorize, Lease lease) {
		synchronized (lock(key)) {
			if (lease != null && active.get(key) != lease) throw Metadata.conflict();
			var row = policy(actor, key);
			if (command.revision() != null && command.revision() != row.revision()) throw Metadata.conflict();
			var policy = row.body();
			if ("incremental".equals(command.action()) && policy.dateField() == null) throw SalesPlan.invalid();
			authorize.run();
			policy.validate(actor, datasets.published(actor, command.id(), command.version()));
			var prior = baseline(actor,key);
			try {
				var state = datasets.accelerate(actor, command, key, policy, prior, authorize);
				log(actor, key, new Run(clock.instant(), lease != null, true,
					state.fromDate() == null ? "全量构建" : "增量起点 " + state.fromDate(), state.batch(), state.loaded(),state.quality(),state.quality().accepted()));
				return state;
			} catch (RuntimeException e) {
				String message = e instanceof RefreshPolicy.Rejected r ? r.detail
					: e instanceof ResponseStatusException status ? switch (status.getStatusCode().value()) {
						case 401, 403 -> "访问权限变化";
						case 409 -> "来源或版本变化";
						case 413 -> "超过数据容量限制";
						case 422 -> "关联键检查失败";
						case 429 -> "构建队列繁忙";
						default -> "构建失败，请检查来源";
					} : "构建失败，请检查来源";
				var report = e instanceof RefreshPolicy.Rejected rejected ? rejected.report : null;
				var good = report!=null && report.previous()!=null ? report.previous() : prior;
				log(actor, key, new Run(clock.instant(), lease != null, false, message, null, null,report,good));
				throw e;
			}
		}
	}

	private void log(Actor actor, String key, Run value) {
		var previous = meta.find(actor.tenant(), LOG, key, Run.class);
		meta.save(actor, LOG, key, previous.map(Asset::revision).orElse(0), value);
	}

	private Instant next(RefreshPolicy policy) {
		return clock.instant().plusSeconds(60L * policy.minutes());
	}

	// 仅在进程内保留短期会话证明。过期、权限变化或重启后必须由本人重新授权。
	@Scheduled(fixedDelay = 30000)
	void tick() {
		active.forEach((key, lease) -> {
			if (clock.instant().isBefore(lease.next()) || !lease.running().compareAndSet(false, true)) return;
			try {
				execute(lease.actor(), key, lease.command(), lease.authorize(), lease);
			} catch (ResponseStatusException e) {
				if (List.of(401, 403, 409).contains(e.getStatusCode().value())) active.remove(key, lease);
			} catch (RuntimeException e) {
				active.remove(key, lease);
			} finally {
				if (active.get(key) == lease) {
					active.replace(key, lease, new Lease(lease.actor(), lease.command(), lease.authorize(),
						clock.instant().plusSeconds(lease.minutes() * 60L), lease.minutes(), new AtomicBoolean()));
				}
			}
		});
	}
}
