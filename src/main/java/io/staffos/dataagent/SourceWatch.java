package io.staffos.dataagent;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Datasets.CheckState;
import io.staffos.dataagent.Datasets.Command;
import io.staffos.dataagent.Datasets.ConnectionCheck;
import io.staffos.dataagent.Datasets.Source;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;

@Component
class SourceWatch {
	static final String KIND = "source-watch";
	record Delta(String column, String before, String after) {}
	record Watch(int sourceRevision, int minutes, Instant next, Map<String,String> baseline,
			Map<String,String> latest, Instant synced, List<Delta> changes, int failures) {}
	record Detail(Asset<Watch> watch, ExternalPools.Stats pool) {}
	record Due(long tenant, String id) {}

	private final Metadata meta;
	private final Warehouse warehouse;
	private final Clock clock;
	private final FileSources files;

	SourceWatch(Metadata meta, Warehouse warehouse, Clock clock, FileSources files) {
		this.meta = meta;
		this.warehouse = warehouse;
		this.clock = clock;
		this.files = files;
	}

	private Asset<Source> source(long tenant, String id) {
		if ("ledger".equals(id)) return Datasets.ledger();
		return meta.require(tenant, "source", id, Source.class);
	}

	private Asset<Watch> saved(long tenant, Asset<Source> source) {
		var row = meta.find(tenant, KIND, source.id(), Watch.class);
		return row.filter(w -> w.body().sourceRevision() == source.revision())
			.orElseGet(() -> new Asset<>(source.id(), row.map(Asset::revision).orElse(0), 0,
				new Watch(source.revision(), 0, null, Map.of(), Map.of(), null, List.of(), 0)));
	}

	Detail detail(long tenant, String id) {
		var asset = source(tenant, id);
		ExternalPools.Stats pool = null;
		if (!asset.body().disabled()) {
			try {
				pool = warehouse.stats(tenant, asset.body().binding());
			} catch (ResponseStatusException ignored) {
				// 密钥不可用时仍允许管理员查看上一次成功同步的字段。
			}
		}
		return new Detail(saved(tenant, asset), pool);
	}

	private Instant next(int minutes) {
		return minutes == 0 ? null : clock.instant().plusSeconds(minutes * 60L);
	}

	Asset<Watch> configure(Actor actor, Command c) {
		meta.lockCatalog(actor.tenant());
		var asset = source(actor.tenant(), c.id());
		var row = saved(actor.tenant(), asset);
		if (asset.body().disabled() || asset.revision() != c.revision() || c.version() == null || c.version() != row.revision())
			throw Metadata.conflict();
		var old = row.body();
		boolean accept = "acceptSchema".equals(c.action());
		if (accept && (old.failures() != 0 || old.changes().isEmpty())) throw Metadata.conflict();
		if (!accept && (c.minutes() == null || !List.of(0, 15, 60, 360, 1440).contains(c.minutes()))) throw SalesPlan.invalid();
		int minutes = accept ? old.minutes() : c.minutes();
		var value = new Watch(asset.revision(), minutes, accept ? old.next() : next(minutes),
			accept ? old.latest() : old.baseline(), old.latest(), old.synced(), accept ? List.of() : old.changes(), old.failures());
		return meta.save(actor, KIND, asset.id(), row.revision(), value);
	}

	static List<Delta> compare(Map<String,String> before, Map<String,String> after) {
		var keys = new java.util.TreeSet<>(before.keySet());
		keys.addAll(after.keySet());
		return keys.stream().filter(k -> !java.util.Objects.equals(before.get(k), after.get(k)))
			.map(k -> new Delta(k, before.get(k), after.get(k))).toList();
	}

	ConnectionCheck inspect(long tenant, long user, String id, int revision, Integer scheduledRevision) {
		var asset = source(tenant, id);
		if (asset.revision() != revision || asset.body().disabled()) throw Metadata.conflict();
		var row = saved(tenant, asset);
		if (scheduledRevision != null && row.revision() != scheduledRevision) throw Metadata.conflict();
		var key = asset.body().binding();
		var columns = new TreeMap<String,String>();
		var views = new ArrayList<Datasets.ViewCheck>();
		var state = CheckState.BINDING_UNAVAILABLE;
		try {
			var binding = warehouse.bindings(tenant).stream().filter(b -> b.key().equals(key)).findFirst().orElse(null);
			if (binding != null) {
				state = CheckState.READY;
				for (String view : binding.views()) {
					long start = System.nanoTime();
					int count = 0;
					var result = CheckState.READY;
					try {
						var fields = warehouse.use(tenant, key, view, Warehouse.Table::fields);
						if (FileSources.isBinding(key)) fields = files.fields(tenant, key, fields);
						count = fields.size();
						for (var f : fields) columns.put(view + "." + f.key(), f.type());
					} catch (Warehouse.ConnectionUnavailable e) {
						result = CheckState.DATABASE_UNAVAILABLE;
					} catch (ResponseStatusException e) {
						result = e.getStatusCode().value() == 400 ? CheckState.INVALID_SCHEMA : CheckState.VIEW_UNAVAILABLE;
					} catch (org.springframework.dao.DataAccessException e) {
						result = CheckState.VIEW_UNAVAILABLE;
					}
					views.add(new Datasets.ViewCheck(view, result, count, (System.nanoTime() - start) / 1000000));
					if (state == CheckState.READY || result == CheckState.DATABASE_UNAVAILABLE) state = result;
					if (result == CheckState.DATABASE_UNAVAILABLE) break;
				}
			}
		} catch (ResponseStatusException ignored) {
			state = CheckState.BINDING_UNAVAILABLE;
		}
		var check = new ConnectionCheck(key, revision, state, clock.instant(), List.copyOf(views));
		var old = row.body();
		boolean ok = state == CheckState.READY;
		// 部分失败不能误报删列。差异一直相对最后一次人工确认的基线计算。
		var current = ok ? columns : old.latest();
		var base = ok && old.synced() == null ? current : old.baseline();
		var updated = new Watch(revision, old.minutes(), next(old.minutes()), base, current,
			ok ? check.at() : old.synced(), compare(base, current), ok ? 0 : old.failures() + 1);
		return meta.atomic(() -> {
			meta.lockCatalog(tenant);
			if (!asset.equals(source(tenant, id))) throw Metadata.conflict();
			meta.saveOwned(tenant, user, KIND, id, row.revision(), updated);
			var previous = meta.find(tenant, "source-check", id, ConnectionCheck.class);
			meta.saveOwned(tenant, user, "source-check", id, previous.map(Asset::revision).orElse(0), check);
			return check;
		});
	}

	// 系统巡检只读取授权视图的表头，不持有平台会话，不查业务行。源修订变化后需重新启用。
	@Scheduled(fixedDelay = 60000)
	void tick() {
		var due = meta.operations().query("SELECT tenant_id,asset_id FROM bi_asset WHERE kind=? ORDER BY changed_at",
			(rs, n) -> new Due(rs.getLong(1), rs.getString(2)), KIND);
		for (var task : due) {
			try {
				var row = meta.require(task.tenant(), KIND, task.id(), Watch.class);
				var plan = row.body();
				if (plan.next() == null || plan.next().isAfter(clock.instant())) continue;
				var src = source(task.tenant(), task.id());
				if (src.revision() != plan.sourceRevision() || src.body().disabled()) continue;
				inspect(task.tenant(), 0, task.id(), src.revision(), row.revision());
			} catch (ResponseStatusException ignored) {
				// 并发手动检查、停用或删除优先。
			} catch (RuntimeException e) {
				org.slf4j.LoggerFactory.getLogger(SourceWatch.class).warn("定时元数据巡检异常 {}", e.getClass().getSimpleName());
			}
		}
	}
}
