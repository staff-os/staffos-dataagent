package io.staffos.dataagent;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import io.staffos.dataagent.Datasets.Version;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.StaffAccess.Policy;
import io.staffos.dataagent.StaffAccess.Subject;

/** 变更只能绑定本人核对过的版本、申请和选择。预览只读定义，不替授权对象执行查询。 */
@Service
final class PolicyReview {
	record Input(int revision, Policy policy, String requestId, Integer requestRevision, String proof) {}
	record Delta(String category, String ref, String label, List<String> added, List<String> removed, int kept) {}
	record Difference(Boolean wasEnabled, boolean enabled, List<Delta> changes) {}
	record History(int revision, long actor, Instant at, Difference difference) {}
	record MetricHint(String key, String metric, String ref, String model) {}
	record Impact(boolean available, List<MetricHint> added, List<MetricHint> removed, int kept) {}
	record Summary(String id, int revision, Difference difference, Impact impact, String proof) {}
	private record Binding(SalesScope editor, Long org, Set<String> codes, int revision,
		String requestId, Integer requestRevision, Policy proposal, Difference change, Impact impact) {}

	private final Metadata meta;
	private final StaffAccess access;
	private final Datasets datasets;
	private final Semantics semantics;
	private final ObjectMapper mapper;
	private final PreviewTickets tickets;

	PolicyReview(Metadata meta, StaffAccess access, Datasets datasets, Semantics semantics, ObjectMapper mapper, Clock clock) {
		this.meta = meta;
		this.access = access;
		this.datasets = datasets;
		this.semantics = semantics;
		this.mapper = mapper;
		this.tickets = new PreviewTickets(clock);
	}

	Object process(Actor actor, Input input, boolean preview, Runnable confirm) {
		actor.manage("access:manage");
		if (input == null || input.revision()<0 || preview && input.proof()!=null
				|| (input.requestId()==null)!=(input.requestRevision()==null)) throw SalesPlan.invalid();
		return meta.atomic(() -> {
			meta.lockCatalog(actor.tenant());
			var proposal = input.policy();
			if (proposal == null || proposal.subject()==null || proposal.member()<=0
					|| proposal.subject()==Subject.USER && (proposal.member()==actor.uid()
						|| access.bootstrap(actor.tenant(),proposal.member()))) throw SalesPlan.invalid();
			if (input.requestId()!=null) {
				actor.manage("request:review");
				if (!proposal.enabled() || proposal.subject()!=Subject.USER) throw SalesPlan.invalid();
				Requests.checkApproval(meta,actor,input.requestId(),input.requestRevision(),proposal.member());
			}
			var previous = meta.find(actor.tenant(),"policy",proposal.id(),Policy.class).orElse(null);
			if ((previous==null ? 0 : previous.revision())!=input.revision()) throw Metadata.conflict();
			// 停用不能依赖业务库可用，字段按已存键回显。
			var versions = proposal.enabled() ? datasets.grantable(actor).stream()
				.collect(Collectors.toMap(Version::ref,v -> v)) : Map.<String,Version>of();
			var next = validate(actor,proposal,versions);
			var old = previous==null ? null : previous.body();
			var change = difference(old,next,versions);
			var impact = impact(actor,old,next);
			var binding = new Binding(actor.scope(),actor.org(),new TreeSet<>(actor.codes()),input.revision(),
				input.requestId(),input.requestRevision(),next,change,impact);
			String hash = PreviewTickets.sha(mapper.writeValueAsBytes(binding));
			confirm.run();
			if (preview) return new Summary(next.id(),input.revision(),change,impact,tickets.issue(actor,hash));
			tickets.consume(actor,input.proof(),hash);
			if (input.requestId()!=null) Requests.approve(meta,actor,input.requestId(),input.requestRevision(),next.member());
			return meta.save(actor,"policy",next.id(),input.revision(),next);
		});
	}

	static Policy validate(Actor actor, Policy p, Map<String,Version> versions) {
		if (!p.enabled()) return new Policy(p.subject(),p.member(),false,List.of(),List.of(),List.of(),List.of(),List.of(),Map.of());
		var scope = actor.scope();
		p.resolve(actor.tenant(),actor.uid(),true,true,false);
		if (!scope.regions().containsAll(p.regions()) || !scope.channels().containsAll(p.channels())
				|| !scope.dimensions().containsAll(p.dimensions()) || !scope.metrics().containsAll(p.metrics())) throw SalesScope.denied();
		if (p.datasets()==null || p.datasets().size()>100 || p.datasets().stream().anyMatch(Objects::isNull)
				|| p.datasets().stream().distinct().count()!=p.datasets().size()
				|| p.datasets().stream().anyMatch(ref -> !versions.containsKey(ref) || !versions.get(ref).legacy())
				|| !p.datasets().isEmpty() && (p.metrics().size()!=SalesPlan.Metric.values().length
					|| p.dimensions().size()!=SalesPlan.Dimension.values().length)
				|| p.modelFields().size()>100) throw SalesScope.denied();
		for (var item : p.modelFields().entrySet()) {
			var available = versions.get(item.getKey());
			var fields = item.getValue();
			if (available==null || available.legacy() || fields==null || fields.isEmpty()
					|| fields.size()>available.fields().size() || fields.stream().distinct().count()!=fields.size()
					|| !available.fields().stream().map(Warehouse.Field::key).toList().containsAll(fields)) throw SalesScope.denied();
		}
		return new Policy(p.subject(),p.member(),true,p.regions(),p.channels(),p.metrics(),p.dimensions(),p.datasets(),new TreeMap<>(p.modelFields()));
	}

	List<History> history(Actor actor, String id) {
		actor.require("data:read");
		actor.manage("access:manage");
		if (id==null || !id.matches("(?:USER|ORG)-[1-9][0-9]{0,18}")) throw SalesPlan.invalid();
		var rows = meta.changes(actor.tenant(),"policy",id,Policy.class);
		var changes = new ArrayList<History>();
		for (int i=0;i<rows.size();i++) {
			var entry = rows.get(i);
			// 窗口外的旧范围未知，不能把首次看到的快照误认为新增授权。
			var last = i+1<rows.size() ? rows.get(i+1) : null;
			Difference delta = entry.revision()==1 || last!=null && last.revision()==entry.revision()-1
				? difference(last==null ? null : last.body(),entry.body(),Map.of()) : null;
			changes.add(new History(entry.revision(),entry.actor(),entry.at(),delta));
		}
		return changes;
	}

	static Difference difference(Policy old, Policy next, Map<String,Version> versions) {
		List<Delta> result = new ArrayList<>();
		add(result,"regions",null,"区域",old==null ? List.of() : old.regions(),next.regions());
		add(result,"channels",null,"渠道",old==null ? List.of() : old.channels(),next.channels());
		add(result,"metrics",null,"周报指标",old==null ? List.of() : old.metrics(),next.metrics());
		add(result,"dimensions",null,"周报分组",old==null ? List.of() : old.dimensions(),next.dimensions());
		var models = new TreeSet<>(next.modelFields().keySet());
		models.addAll(next.datasets());
		if (old!=null) {
			models.addAll(old.datasets());
			models.addAll(old.modelFields().keySet());
		}
		for (String ref : models) {
			var version = versions.get(ref);
			var fields = version==null ? Map.<String,String>of() : version.fields().stream()
				.collect(Collectors.toMap(Warehouse.Field::key,Warehouse.Field::name));
			var name = version==null ? ref : version.name()+" v"+ref.substring(ref.lastIndexOf('@')+1);
			add(result,"model",ref,name,selected(old,ref,fields),selected(next,ref,fields));
		}
		return new Difference(old==null ? null : old.enabled(),next.enabled(),result);
	}

	private static List<String> selected(Policy policy,String ref,Map<String,String> names) {
		if (policy==null) return List.of();
		if (policy.datasets().contains(ref)) return List.of("全部明细字段");
		return policy.modelFields().getOrDefault(ref,List.of()).stream().map(key -> {
			String label = names.get(key);
			return label==null || label.equals(key) ? key : label+" ("+key+")";
		}).toList();
	}

	private static void add(List<Delta> output,String category,String ref,String label,Collection<?> before,Collection<?> after) {
		Set<String> old = new TreeSet<>(), added = new TreeSet<>();
		before.forEach(v -> old.add(v.toString()));
		after.forEach(v -> added.add(v.toString()));
		int count = added.size();
		added.removeAll(old);
		var removed = new TreeSet<>(old);
		after.forEach(v -> removed.remove(v.toString()));
		if (!added.isEmpty() || !removed.isEmpty())
			output.add(new Delta(category,ref,label,List.copyOf(added),List.copyOf(removed),count-added.size()));
	}

	private Impact impact(Actor actor, Policy old, Policy next) {
		if (!next.enabled() || !actor.has("metric:read") || !actor.has("data:read"))
			return new Impact(false,List.of(),List.of(),0);
		var inventory = semantics.inventory(actor);
		var before = candidates(actor,old,inventory);
		var after = candidates(actor,next,inventory);
		var added = new TreeMap<>(after);
		added.keySet().removeAll(before.keySet());
		before.keySet().removeAll(after.keySet());
		return new Impact(true,List.copyOf(added.values()),List.copyOf(before.values()),after.size()-added.size());
	}

	// 对管理员可见且未隔离的指标，只用字段、范围及依赖做静态校验。没有成员会话，也不代发数据请求。
	private Map<String,MetricHint> candidates(Actor reviewer, Policy policy, Semantics.Inventory inventory) {
		var names = new TreeMap<String,MetricHint>();
		if (policy==null || !policy.enabled()) return names;
		var visible = new HashMap<String,Datasets.Definition>();
		inventory.visible().forEach((ref,def) -> {
			if (policy.datasets().contains(ref)) visible.put(ref,def);
			if (policy.modelFields().containsKey(ref)) {
				var fields = Set.copyOf(policy.modelFields().get(ref));
				visible.put(ref,def.catalog().withFields(def.fields().stream().filter(f -> fields.contains(f.key())).toList()));
			}
		});
		var range = policy.resolve(reviewer.tenant(),reviewer.uid(),false,false,false);
		inventory.library().executable().filter(r -> Semantics.available(range,r,visible,inventory.history(),Set.of()))
			.forEach(r -> {
				var ref = r.spec().dataset()+"@"+r.spec().version();
				String model = visible.get(ref).name()+" v"+r.spec().version();
				names.put(r.key(),new MetricHint(r.key(),r.spec().name()+" v"+r.version(),ref,model));
			});
		return names;
	}
}
