package io.staffos.dataagent;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import io.staffos.dataagent.Datasets.Dataset;
import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;

/** 比较的是发布定义。数据试算分别直读两版来源，不将旧定义误当作历史数据快照。 */
@Service
class ModelRevisions {
	record Request(String reason, boolean isolate) {}
	record Rollback(int from, int target, String reason, boolean isolate, long applicant, Instant requested,
			Map<String,Integer> pins, Datasets.Impact impact, boolean scheduled) {}
	record Receipt(int version, Rollback request, long reviewer, Instant at) {}
	record Column(String key, String change, Field before, Field after, List<String> metrics) {}
	record Analysis(int current, Integer target, List<String> changes, List<Column> columns,
			Datasets.Impact impact, boolean scheduled, List<String> metrics, List<Receipt> history) {}
	record Observed(long rows, Map<String,String> sums, Map<String,Long> missing, Instant at) {}
	record Trial(Observed before, Observed after) {}

	static final String KIND = "model-rollback";
	private final Datasets datasets;
	private final Metadata meta;
	private final Clock clock;

	ModelRevisions(Datasets datasets, Metadata meta, Clock clock) {
		this.datasets=datasets;
		this.meta=meta;
		this.clock=clock;
	}

	static boolean scheduled(Metadata meta, long tenant, String ref) {
		return meta.find(tenant,ServiceSchedules.KIND,ref,ServiceSchedules.Plan.class)
			.filter(s -> s.body().phase()!=ServiceSchedules.Phase.PAUSED).isPresent();
	}

	Object compare(Actor actor, String id, int revision, Integer version, boolean trial) {
		if (!datasets.editor(actor) && !datasets.reviewer(actor)) throw SalesScope.denied();
		if (id==null || "sales".equals(id)) throw SalesPlan.invalid();
		var asset=meta.require(actor.tenant(),"dataset",id,Dataset.class);
		var item=asset.body();
		if (asset.revision()!=revision || item.version()<1 || item.published()==null || version!=null && version>item.version())
			throw Metadata.conflict();
		var next=version==null ? item.draft() : datasets.published(actor,id,version);
		if (next==null) throw Metadata.conflict();
		if (!trial) return analyze(actor,asset,version,next);
		actor.require("data:profile");
		actor.require("data:preview");
		var current=datasets.published(actor,id,item.version());
		var first=datasets.revisions(actor.tenant(),current);
		var second=datasets.revisions(actor.tenant(),next);
		var results=new Trial(observe(actor,current),observe(actor,next));
		if (asset.revision()!=meta.require(actor.tenant(),"dataset",id,Dataset.class).revision()
			|| !Objects.equals(first,datasets.revisions(actor.tenant(),current))
			|| !Objects.equals(second,datasets.revisions(actor.tenant(),next))) throw Metadata.conflict();
		return results;
	}

	private Analysis analyze(Actor actor, Asset<Dataset> asset, Integer version, Definition next) {
		var before=asset.body().published();
		var changes=new ArrayList<String>();
		if (!before.name().equals(next.name())) changes.add("名称 · "+before.name()+" → "+next.name());
		if (!Objects.equals(before.grain(),next.grain())) changes.add("业务粒度变更");
		if (!before.view().equals(next.view())) changes.add("更换来源 · "+before.view()+" → "+next.view());
		else if (!before.source().equals(next.source())) changes.add("更换主连接 · 视图名保持 "+next.view());
		if (!Objects.equals(before.join(),next.join()) || !before.relatedFields().equals(next.relatedFields())) changes.add("关联表、条件或输出映射变更");
		if (!Objects.equals(before.preparation(),next.preparation())) changes.add("数据准备规则变更");
		var identity=identity(before,next);
		if (!before.fields().stream().map(identity).toList().equals(next.fields().stream().map(identity).toList()))
			changes.add("输出列或顺序变更");
		var ref=asset.id()+"@"+asset.body().version();
		var reports = actor.has("metric:read") ? meta.list(actor.tenant(),"release",Semantics.Release.class).stream()
			.map(Asset::body).filter(r->asset.id().equals(r.spec().dataset()) && r.spec().version()==asset.body().version()).toList()
			: List.<Semantics.Release>of();
		var history=meta.list(actor.tenant(),KIND,Receipt.class).stream()
			.filter(a -> a.id().startsWith(asset.id()+"@")).limit(10).map(Asset::body).toList();
		return new Analysis(asset.body().version(),version,changes,columns(before,next,reports),
			datasets.dependencies(actor.tenant(),asset.id(),asset.body().version()),scheduled(meta,actor.tenant(),ref),
			reports.stream().map(ModelRevisions::label).sorted().toList(),history);
	}

	private static String label(Semantics.Release r) { return r.spec().name()+" v"+r.version(); }

	// 同一输入按物理键追踪改名，切换主来源时用模型内唯一的业务名称对齐，避免列号碰撞。
	private static Function<Field,String> identity(Definition before, Definition next) {
		return Objects.equals(before.source(), next.source()) && Objects.equals(before.view(), next.view()) ? Field::key : Field::name;
	}

	static List<Column> columns(Definition before, Definition next, List<Semantics.Release> reports) {
		var identity=identity(before,next);
		var old=before.fields().stream().collect(Collectors.toMap(identity,Function.identity()));
		var fresh=next.fields().stream().collect(Collectors.toMap(identity,Function.identity()));
		var keys=new LinkedHashSet<String>();
		before.fields().forEach(f->keys.add(identity.apply(f)));
		next.fields().forEach(f->keys.add(identity.apply(f)));
		var list=new ArrayList<Column>();
		var actual = Calculations.formulas(before).stream().collect(Collectors.toMap(Calculations.Formula::key, Function.identity()));
		var changed = new HashSet<String>();
		for (var formula : Calculations.formulas(next)) {
			if (!formula.equals(actual.remove(formula.key())) || formula.inputs().stream().anyMatch(changed::contains))
				changed.add(formula.key());
		}
		changed.addAll(actual.keySet());
		var lineage = Calculations.lineage(before);
		for (var label : keys) {
			var a=old.get(label);
			var b=fresh.get(label);
			if (a == null) {
				list.add(new Column(b.key(),"新增",null,b,List.of()));
				continue;
			}
			var key=a.key();
			var diff = b==null ? "移除" :
				!a.type().equals(b.type()) || a.role()!=b.role() ? "类型或角色变化" :
				!a.key().equals(b.key()) ? "来源列变化" :
				changed.contains(key) ? "计算规则变化" : !a.equals(b) ? "定义变化" : "相同";
			var affected = new HashSet<>(Set.of(key));
			lineage.forEach((target, inputs) -> {
				if (inputs.contains(key)) affected.add(target);
			});
			boolean all = before.preparation()!=null && affected.stream().anyMatch(before.preparation()::changesRows);
			Set<String> used=new HashSet<>();
			boolean more;
			do {
				more=false;
				for (var r:reports) {
					var s=r.spec();
					if (all || affected.contains(s.field()) || MetricFilters.keys(s).stream().anyMatch(affected::contains) || used.contains(s.left()) || used.contains(s.right()))
						more |= used.add(r.key());
				}
			} while (more);
			list.add(new Column(key,diff,a,b,reports.stream().filter(r->used.contains(r.key())).map(ModelRevisions::label).sorted().toList()));
		}
		return list;
	}

	Observed observe(Actor actor, Definition d) {
		return datasets.use(actor,d,table -> {
			var columns = new ArrayList<>(List.of("COUNT(*)"));
			for (var f:d.fields()) {
				var key=table.quote(f.key());
				columns.add("COUNT("+key+")");
				if (f.role()==Role.MEASURE) columns.add("SUM("+key+")");
			}
			var scoped = datasets.scoped(actor,d,table);
			String sql="SELECT "+String.join(",",columns)+" FROM ("+scoped.statement()+") observed_fields";
			return table.jdbc().queryForObject(sql,scoped.parameters(),(rs,row) -> {
				var sums=new java.util.LinkedHashMap<String,String>();
				var missing=new java.util.LinkedHashMap<String,Long>();
				long count=rs.getLong(1);
				int offset=2;
				for (var f:d.fields()) {
					missing.put(f.key(),count-rs.getLong(offset++));
					if (f.role()==Role.MEASURE) {
						var sum=Explorer.aggregateValue(rs, offset++, table.engine()==Warehouse.Engine.HIVE);
						if (sum!=null) sums.put(f.key(),sum.precision()+Math.abs((long)sum.scale())>150 ? sum.toString() : sum.toPlainString());
					}
				}
				return new Observed(count,sums,missing,clock.instant());
			});
		});
	}
}
