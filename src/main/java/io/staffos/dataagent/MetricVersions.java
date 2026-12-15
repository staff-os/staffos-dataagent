package io.staffos.dataagent;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import io.staffos.dataagent.Semantics.Metric;
import io.staffos.dataagent.Semantics.Release;
import io.staffos.dataagent.StaffAccess.Actor;

/** 旧版必须留有明确的保留记录。历史定义本身不授予执行权，隔离记录始终优先。 */
@Service
class MetricVersions {
	static final String PIN = "metric-retained";
	static final String BLOCK = "metric-isolated";
	record Retained(int successor, long reviewer, Instant at) {}
	record Isolation(long reviewer, Instant at, String reason, Impact impact) {}
	record Target(int version, String proof) {}
	record Impact(String key, int revision, int dependentVersions, long studies, long boards,
			long subscriptions, long guides, String signature) {}
	record Preview(Impact impact, String proof) {}

	private final Metadata meta;
	private final Clock clock;
	private final NamedParameterJdbcTemplate jdbc;
	private final PreviewTickets tickets;

	MetricVersions(Metadata meta, Clock clock) {
		this.meta = meta;
		this.clock = clock;
		this.jdbc = new NamedParameterJdbcTemplate(meta.operations());
		this.tickets = new PreviewTickets(clock);
	}

	void retain(Actor actor, Release old, Release next) {
		if (old == null || meta.find(actor.tenant(),BLOCK,old.key(),Isolation.class).isPresent()) return;
		meta.save(actor,PIN,old.key(),0,new Retained(next.version(),actor.uid(),clock.instant()));
	}

	// 只核对当前这棵树里的自定义版本。两版试算最多 64 个节点，无需加载所有历史。
	void check(long tenant, Collection<Release> nodes) {
		var keys = nodes.stream().filter(r -> !Semantics.SALES.contains(r) && r.version()>0).map(Release::key).toList();
		if (keys.isEmpty()) return;
		var disabled = jdbc.queryForObject("SELECT COUNT(*) FROM bi_asset WHERE tenant_id=:tenant AND kind=:kind AND asset_id IN (:keys)",
			Map.of("tenant",tenant,"kind",BLOCK,"keys",keys),Long.class);
		if (disabled == null || disabled != 0L) throw SalesScope.denied();
	}

	Preview preview(Actor actor, String id, int revision, Target target, boolean reviewer) {
		actor.manage("data:manage");
		actor.require(reviewer ? "metric:publish" : "metric:edit");
		if (target == null || target.proof() != null) throw SalesPlan.invalid();
		var impact = inspect(actor.tenant(),id,revision,target.version());
		var proof = reviewer && meta.find(actor.tenant(),BLOCK,impact.key(),Isolation.class).isEmpty()
			? tickets.issue(actor,impact.signature()) : null;
		return new Preview(impact,proof);
	}

	Isolation isolate(Actor actor, String id, int revision, Target target, String reason) {
		actor.manage("data:manage");
		actor.require("metric:publish");
		if (target == null || target.proof() == null || reason == null || reason.isBlank() || reason.length() > 300)
			throw SalesPlan.invalid();
		meta.lockCatalog(actor.tenant());
		var impact = inspect(actor.tenant(),id,revision,target.version());
		tickets.consume(actor,target.proof(),impact.signature());
		var record = new Isolation(actor.uid(),clock.instant(),reason.strip(),impact);
		meta.save(actor,BLOCK,impact.key(),0,record);
		return record;
	}

	// 用反向索引追踪所有上层版本。共享依赖去重，接口只返回登记数量，不泄露个人作品标题。
	private Impact inspect(long tenant, String id, int revision, int version) {
		if (id == null || version < 1 || revision < 1) throw SalesPlan.invalid();
		var asset = meta.require(tenant,"metric",id,Metric.class);
		if (asset.revision()!=revision) throw Metadata.conflict();
		var key = id + "@" + version;
		var target = meta.require(tenant,"release",key,Release.class).body();
		if (!target.code().equals(id) || target.version()!=version) throw Metadata.conflict();
		var parents = new HashMap<String,List<String>>();
		for (var r : meta.list(tenant,"release",Release.class)) {
			var s = r.body().spec();
			if (!s.op().composite()) continue;
			for (var child : List.of(s.left(),s.right()))
				parents.computeIfAbsent(child,k -> new ArrayList<>()).add(r.id());
		}
		var affected = new HashSet<String>();
		var queue = new ArrayDeque<>(List.of(key));
		while (!queue.isEmpty()) {
			var node = queue.removeFirst();
			if (affected.add(node)) queue.addAll(parents.getOrDefault(node,List.of()));
		}
		var stamps = new TreeSet<String>();
		stamps.add("target:" + key + ":" + revision);
		affected.forEach(k -> stamps.add("release:" + k));
		watch(tenant,stamps,BLOCK,Isolation.class,b -> affected.contains(b.impact().key()));
		long studies = watch(tenant,stamps,"study",Studies.Notebook.class,
			s -> s.steps().stream().anyMatch(step -> affected.contains(step.query().metric())));
		long boards = watch(tenant,stamps,"board",Boards.Board.class,
			b -> b.tiles().stream().anyMatch(tile -> affected.contains(tile.metric())));
		long subscriptions = watch(tenant,stamps,"subscription",Reports.Subscription.class,
			s -> affected.contains(s.template().metric()));
		long guides = watch(tenant,stamps,"guide",Guides.Guide.class,
			g -> affected.contains(g.metric()) || g.steps()!=null && g.steps().stream().anyMatch(step -> affected.contains(step.query().metric())));
		String signature = PreviewTickets.sha(String.join("\n",stamps).getBytes(StandardCharsets.UTF_8));
		return new Impact(key,revision,affected.size()-1,studies,boards,subscriptions,guides,signature);
	}

	private <T> long watch(long tenant, Set<String> stamps, String kind, Class<T> type, Predicate<T> used) {
		long count = 0;
		for (var item : meta.list(tenant,kind,type)) {
			if (used.test(item.body())) {
				stamps.add(kind + ":" + item.id() + ":" + item.revision());
				count++;
			}
		}
		return count;
	}
}
