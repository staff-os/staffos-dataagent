package io.staffos.dataagent;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Materializations.Request;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;

@Service
class ServiceSchedules {
	static final String KIND = "mart-service";
	enum Phase { REVIEW, READY, WAITING, RUNNING, RETRY, QUALITY, BLOCKED, PAUSED }
	record Plan(String id, int version, String name, long applicant, Long reviewer, List<String> regions,
			List<String> channels, List<String> fields, Map<String,Integer> revisions, RefreshPolicy policy,
			String upstream, String grant, Phase phase, Instant next, int failures, Instant success, String message,
			String applicantStamp, String reviewerStamp, Instant acknowledged, Long acknowledgedBy, QualityReport quality) {
		String ref() { return id + "@" + version; }
		boolean enabled() { return reviewer != null && phase != Phase.PAUSED && phase != Phase.BLOCKED; }
		boolean covers(Actor actor) {
			return actor.scope().channels().containsAll(channels) && actor.scope().regions().containsAll(regions);
		}
		Plan update(Long approved, Phase status, Instant due, int errors, Instant completed, String note) {
			return new Plan(id,version,name,applicant,approved,regions,channels,fields,revisions,policy,upstream,grant,status,due,errors,completed,note,
				applicantStamp,reviewerStamp,null,null,quality);
		}
		Plan measured(QualityReport report) {
			return new Plan(id,version,name,applicant,reviewer,regions,channels,fields,revisions,policy,upstream,grant,
				phase,next,failures,success,message,applicantStamp,reviewerStamp,acknowledged,acknowledgedBy,report);
		}
		Plan approve(long uid, String stamp, Instant due) {
			return new Plan(id,version,name,applicant,uid,regions,channels,fields,revisions,policy,upstream,grant,
				Phase.READY,due,0,null,"服务任务已批准",applicantStamp,stamp,null,null,null);
		}
		boolean incident() {
			return phase==Phase.RETRY || phase==Phase.QUALITY || phase==Phase.BLOCKED;
		}
		Plan acknowledge(long uid, Instant at) {
			return new Plan(id,version,name,applicant,reviewer,regions,channels,fields,revisions,policy,upstream,grant,
				phase,next,failures,success,message,applicantStamp,reviewerStamp,at,uid,quality);
		}
		Plan display() {
			return new Plan(id,version,name,applicant,reviewer,regions,channels,fields,revisions,policy,upstream,null,
				phase,next,failures,success,message,null,null,acknowledged,acknowledgedBy,quality);
		}
	}
	record Entry(String ref, int revision, Plan plan, boolean approve, boolean control) {}
	record Event(Instant time, Phase phase, String message, long actor, QualityReport quality) {}
	record Due(long tenant, String id) {}

	private final Metadata meta;
	private final Datasets datasets;
	private final SchedulingAccess permissions;
	private final ServiceIdentity identity;
	private final Clock clock;

	ServiceSchedules(Metadata meta, Datasets datasets, ServiceIdentity identity, Clock clock, SchedulingAccess permissions) {
		this.permissions = permissions;
		this.meta = meta;
		this.datasets = datasets;
		this.identity = identity;
		this.clock = clock;
	}

	private Entry entry(Actor actor, Asset<Plan> item) {
		var plan = item.body();
		return new Entry(item.id(), item.revision(), plan.display(), actor.has("data:publish") && actor.uid() != plan.applicant(),
			actor.uid() == plan.applicant() || actor.has("data:publish"));
	}

	private void validateGraph(long tenant, String ref, String parent, Actor actor) {
		var seen = new HashSet<String>();
		seen.add(ref);
		while (parent != null) {
			if (!seen.add(parent) || seen.size() > 16) throw SalesPlan.invalid();
			var upstream = meta.require(tenant, KIND, parent, Plan.class).body();
			if (!upstream.enabled() || !upstream.covers(actor)) throw SalesScope.denied();
			parent = upstream.upstream();
		}
	}

	Object manage(Actor actor, Request c, Runnable authorize) {
		actor.manage("data:manage");
		for (var code : List.of("data:read","data:preview","data:accelerate","data:profile")) actor.require(code);
		if (!identity.enabled()) throw SalesScope.denied();
		long tenant = actor.tenant();
		if ("serviceStatus".equals(c.action())) {
			var alerts=meta.list(tenant,KIND,Plan.class).stream().map(Asset::body)
				.filter(p -> p.covers(actor) && p.incident() && p.acknowledged()==null).count();
			return Map.of("access",permissions.status(actor),"alerts",alerts);
		}
		if ("serviceList".equals(c.action())) return meta.list(tenant, KIND, Plan.class).stream()
			.filter(a -> a.body().covers(actor)).map(a -> entry(actor,a)).toList();
		if (c.id() == null || c.version()<1 || c.revision()==null) throw SalesPlan.invalid();
		var ref = c.id()+"@"+c.version();
		if ("serviceHistory".equals(c.action())) {
			if (!meta.require(tenant,KIND,ref,Plan.class).body().covers(actor)) throw SalesScope.denied();
			return meta.changes(tenant,KIND,ref,Plan.class).stream().filter(v -> v.body().covers(actor))
				.map(v -> new Event(v.at(),v.body().phase(),(v.body().acknowledged()!=null?"已确认告警 · ":"")+v.body().message(),v.actor(),
					v.body().phase()==Phase.READY || v.body().phase()==Phase.QUALITY ? v.body().quality() : null)).toList();
		}
		if ("serviceRun".equals(c.action())) {
			var current = meta.require(tenant,KIND,ref,Plan.class);
			if (!entry(actor,current).control() || !current.body().covers(actor)) throw SalesScope.denied();
			if (current.revision()!=c.revision()) throw Metadata.conflict();
			authorize.run();
			return entry(actor, execute(tenant,current,actor.uid()));
		}
		return meta.atomic(() -> {
			meta.lockCatalog(tenant);
			var current = meta.find(tenant,KIND,ref,Plan.class);
			if (current.map(Asset::revision).orElse(0) != c.revision()) throw Metadata.conflict();
			if (current.isPresent() && !current.get().body().covers(actor)) throw SalesScope.denied();
			Plan plan;
			if ("serviceSubmit".equals(c.action())) {
				if (current.isPresent() && current.get().body().phase()!=Phase.PAUSED && current.get().body().phase()!=Phase.BLOCKED)
					throw Metadata.conflict();
				if (!permissions.status(actor).otherReviewer()) throw Metadata.conflict();
				if (c.policy()==null || c.policy().minutes()==0) throw SalesPlan.invalid();
				var model = datasets.published(actor,c.id(),c.version());
				c.policy().validate(actor,model);
				validateGraph(tenant,ref,c.upstream(),actor);
				var pins = datasets.revisions(tenant,model);
				if (pins==null) throw SalesPlan.invalid();
				plan = new Plan(c.id(),c.version(),model.name(),actor.uid(),null,actor.scope().regions(),actor.scope().channels(),
					model.fields().stream().map(Warehouse.Field::key).toList(),pins,c.policy(),c.upstream(),UUID.randomUUID().toString(),
					Phase.REVIEW,null,0,null,"等待其他发布人复核",permissions.stamp(tenant,actor.uid(),false),null,null,null,null);
			} else {
				var row = current.orElseThrow(SalesScope::denied);
				var old = row.body();
				if ("serviceApprove".equals(c.action())) {
					if (!entry(actor,row).approve()) throw SalesScope.denied();
					if (old.phase()!=Phase.REVIEW) throw Metadata.conflict();
					validateGraph(tenant,ref,old.upstream(),actor);
					plan = old.approve(actor.uid(),permissions.stamp(tenant,actor.uid(),true),clock.instant().plusSeconds(old.policy().minutes()*60L));
					worker(tenant,plan);
				} else if ("serviceAcknowledge".equals(c.action())) {
					if (!entry(actor,row).control()) throw SalesScope.denied();
					if (!old.incident() || old.acknowledged()!=null) throw Metadata.conflict();
					plan = old.acknowledge(actor.uid(),clock.instant());
				} else if ("servicePause".equals(c.action())) {
					if (!entry(actor,row).control()) throw SalesScope.denied();
					plan = old.update(null,Phase.PAUSED,null,0,null,"已撤销授权，重新启用需复核");
				} else throw SalesPlan.invalid();
			}
			authorize.run();
			return entry(actor,meta.save(actor,KIND,ref,c.revision(),plan));
		});
	}

	private Actor worker(long tenant, Plan plan) {
		var worker = identity.worker(tenant,plan);
		var model = datasets.published(worker,plan.id(),plan.version());
		if (!plan.revisions().equals(datasets.revisions(tenant,model))) throw Metadata.conflict();
		plan.policy().validate(worker,model);
		return worker;
	}

	private boolean ready(long tenant, Plan p) {
		if (p.upstream()==null) return true;
		var parent = meta.find(tenant,KIND,p.upstream(),Plan.class).map(Asset::body).orElse(null);
		return parent!=null && parent.phase()==Phase.READY && parent.success()!=null
			&& parent.success().isAfter(clock.instant().minusSeconds(3600))
			&& (p.success()==null || parent.success().isAfter(p.success()));
	}

	static boolean transientFailure(int status) {
		return status==429 || status==502 || status==503 || status==504;
	}

	private Asset<Plan> execute(long tenant, Asset<Plan> row, long user) {
		var p = row.body();
		if (!p.enabled() || p.phase()==Phase.RUNNING) throw Metadata.conflict();
		if (!ready(tenant,p)) {
			var parent=meta.find(tenant,KIND,p.upstream(),Plan.class);
			if (parent.isEmpty() || !parent.get().body().enabled()) return block(tenant,row,"上游已停用或阻断，请处理后重新申请");
			return meta.saveOwned(tenant,user,KIND,row.id(),row.revision(),p.update(p.reviewer(),Phase.WAITING,
				clock.instant().plusSeconds(60),p.failures(),p.success(),"等待上游成功产生新批次"));
		}
		var claim = meta.saveOwned(tenant,user,KIND,row.id(),row.revision(),p.update(p.reviewer(),Phase.RUNNING,
			clock.instant().plusSeconds(900),p.failures(),p.success(),"正在构建"));
		Plan result;
		try {
			var worker = worker(tenant,p);
			var c = new Request(p.policy().dateField()==null?"refresh":"incremental",p.id(),p.version(),null,null);
			String key = datasets.partition(worker,c);
			var state = datasets.accelerate(worker,c,key,p.policy(),p.quality()==null?null:p.quality().accepted(),() -> {
				if (meta.require(tenant,KIND,row.id(),Plan.class).revision()!=claim.revision() || !worker.equals(worker(tenant,p)))
					throw Metadata.conflict();
			});
			var now=clock.instant();
			result = p.update(p.reviewer(),Phase.READY,now.plusSeconds(p.policy().minutes()*60L),0,now,
				(state.fromDate()==null?"全量":"增量")+" · 读取 "+state.loaded()+" 行 · "+state.batch()).measured(state.quality());
		} catch (RuntimeException e) {
			int status = e instanceof ResponseStatusException ex ? ex.getStatusCode().value() : 500;
			int failures=p.failures()+1;
			boolean retry=transientFailure(status) && failures<=3;
			String note = e instanceof RefreshPolicy.Rejected r ? r.detail : switch (status) {
				case 401,403,409 -> "授权、上游或模型版本已变更";
				case 422 -> "关联键不唯一";
				case 429 -> "构建资源繁忙";
				default -> "请检查数据来源和执行资源";
			};
			if (e instanceof RefreshPolicy.Rejected rejected && rejected.report!=null) {
				// 只拦截候选批次。保留尚在有效期且授权未变的上次成功结果，等待修复后人工重跑。
				result = p.update(p.reviewer(),Phase.QUALITY,null,failures,p.success(),note).measured(rejected.report);
			} else {
				result = p.update(p.reviewer(),retry?Phase.RETRY:Phase.BLOCKED,retry?clock.instant().plusSeconds(60L<<(failures-1)):null,
					failures,p.success(),note);
			}
		}
		return meta.saveOwned(tenant,-1,KIND,row.id(),claim.revision(),result);
	}

	private Asset<Plan> block(long tenant,Asset<Plan> row,String note) {
		var p=row.body();
		return meta.saveOwned(tenant,-1,KIND,row.id(),row.revision(),
			p.update(p.reviewer(),Phase.BLOCKED,null,p.failures()+1,p.success(),note));
	}

	// 权限检查独立于建表周期。已撤权或过期的任务不能因上游等待而无限延期。
	private boolean revoked(long tenant,Asset<Plan> row) {
		var p=row.body();
		if (!p.enabled() && p.phase()!=Phase.REVIEW) return false;
		try {
			if (p.phase()==Phase.REVIEW) {
				if (!permissions.stamp(tenant,p.applicant(),false).equals(p.applicantStamp())) throw SalesScope.denied();
			} else worker(tenant,p);
			return false;
		} catch (RuntimeException e) {
			String reason=e instanceof ResponseStatusException status && status.getStatusCode().value()==503
				? "StaffOS 调度授权过期或不可用，恢复后请重新复核" : "人员权限、模型或来源修订已变化，请重新复核";
			block(tenant,row,reason);
			return true;
		}
	}

	@Scheduled(fixedDelayString="${dataagent.service.interval-ms:30000}")
	void tick() {
		var tasks=meta.operations().query("SELECT tenant_id,asset_id FROM bi_asset WHERE kind=? ORDER BY changed_at",
			(rs,n)->new Due(rs.getLong(1),rs.getString(2)),KIND);
		for (var task:tasks) {
			try {
				var row=meta.require(task.tenant(),KIND,task.id(),Plan.class);
				var p=row.body();
				if (revoked(task.tenant(),row) || p.next()==null || p.next().isAfter(clock.instant())) continue;
				if (p.phase()==Phase.RUNNING) {
					meta.saveOwned(task.tenant(),-1,KIND,row.id(),row.revision(),p.update(p.reviewer(),Phase.RETRY,clock.instant(),
						p.failures(),p.success(),"上次执行超时或中断，等待重试"));
				} else execute(task.tenant(),row,-1);
			} catch (ResponseStatusException ignored) {
				// 抢占失败或人工暂停，以元数据库的最新修订为准。
			} catch (RuntimeException e) {
				org.slf4j.LoggerFactory.getLogger(ServiceSchedules.class).warn("服务调度失败 {}",e.getClass().getSimpleName());
			}
		}
	}
}
