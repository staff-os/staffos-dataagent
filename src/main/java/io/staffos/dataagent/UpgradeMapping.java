package io.staffos.dataagent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Explorer.Query;
import io.staffos.dataagent.Semantics.Release;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Field;

/** 旧版本只用于核对作品中的字段和引用。可执行版本另由当前账号的指标目录提供。 */
record UpgradeMapping(Actor actor, Map<String,Definition> models, Map<String,Release> history,
		Map<String,Release> current, Set<String> executable) {
	record Change(String part, String from, int oldVersion, int oldModel, String to, Integer version, Integer model,
			String unit, String meaning, boolean changed, boolean stopped, String problem, List<String> fields) {}
	record Step(Change change, Query original, Query replacement) {
		boolean compare() {
			return change.changed() && !change.stopped() && Objects.equals(change.model(),change.oldModel());
		}
		String reason() {
			if (compare()) return "";
			if (!change.changed()) return "沿用现有口径";
			return change.stopped() ? "原版本不可执行，未读取原值" : "数据集版本变化，不直接比较";
		}
	}

	Step step(String part, Query query) {
		var from = history.get(query.metric());
		if (from == null || !Semantics.available(actor,from,models,history,Set.of())) throw SalesScope.denied();
		var before = model(from);
		Explorer.validateRange(actor,before,query);
		var to = current.get(from.code());
		boolean stopped = !executable.contains(from.key());
		String problem = "";
		List<String> fields = new ArrayList<>();
		Query next = null;
		if (to == null || to.version() < from.version()) {
			if (stopped) problem = "暂无可用替代版本，请联系指标负责人检查发布状态和上层公式。";
			else to = from;
		}
		if (problem.isEmpty()) {
			if (!to.spec().unit().equals(from.spec().unit())) problem = "计量单位发生变化，请人工核对单位并重新设计。";
			else if (!to.spec().dataset().equals(from.spec().dataset())) problem = "指标已切换至其他数据集，请人工重新绑定。";
			else {
				next = replace(query, to.key(),before,model(to),fields);
				if (next == null) problem = "分组、时间或筛选字段无法一一对应，请核对字段名称和类型。";
				else Explorer.validateRange(actor,model(to),next);
			}
		}
		var change = new Change(part,from.spec().name(),from.version(),from.spec().version(),
			to == null ? null : to.spec().name(),to == null ? null : to.version(),to == null ? null : to.spec().version(),
			from.spec().unit(),to==null ? null : to.spec().meaning(),to != null && !to.equals(from),stopped,problem,List.copyOf(fields));
		return new Step(change,query,next);
	}

	private Definition model(Release release) {
		var spec = release.spec();
		var model = models.get(spec.dataset()+"@"+spec.version());
		if (model == null) throw SalesScope.denied();
		return model;
	}

	static Query replace(Query original, String metric, Definition before, Definition after, List<String> mappings) {
		var keys = new java.util.LinkedHashSet<>(original.groups());
		keys.addAll(original.filters().keySet());
		if (original.time()!=null) keys.add(original.time());
		var names = new LinkedHashMap<String,String>();
		for (var key : keys) {
			var source = before.fields().stream().filter(f -> f.key().equals(key)).findFirst().orElseThrow(SalesScope::denied);
			var field = match(source,before,after);
			if (field == null || names.containsValue(field.key())) return null;
			names.put(key,field.key());
			if (!key.equals(field.key())) mappings.add(source.name() + " · " + key + " → " + field.key());
		}
		var filters = new LinkedHashMap<String,String>();
		original.filters().forEach((key,value) -> filters.put(names.get(key),value));
		return new Query(metric,original.groups().stream().map(names::get).toList(),filters,
			names.get(original.time()),original.start(),original.end(),original.compare());
	}

	private static Field match(Field source, Definition before, Definition after) {
		if (before == after) return source;
		if (before.fields().stream().filter(f -> f.name().equals(source.name())).count()!=1) return null;
		var targets = after.fields().stream().filter(f -> f.name().equals(source.name())).toList();
		if (targets.size()!=1) return null;
		var target = targets.get(0);
		if (source.role()!=target.role()) return null;
		var family = Federation.family(source.type());
		if (!source.type().equals(target.type()) && (family.isEmpty() || !family.equals(Federation.family(target.type())))) return null;
		// 授权列不可与普通业务列互换，也不能把区域改成渠道。
		var reserved = Set.of("region","channel");
		if (!target.key().equals(source.key()) && (reserved.contains(source.key()) || reserved.contains(target.key()))) return null;
		return target;
	}
}
