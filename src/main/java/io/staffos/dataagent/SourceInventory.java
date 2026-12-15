package io.staffos.dataagent;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.stereotype.Service;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.StaffAccess.Actor;

// 目录使用上次成功巡检的表头，不扫描未登记的库表或请求业务行。
@Service
class SourceInventory {
	record Usage(String model, String version, String purpose, List<String> metrics) {}
	record Column(String name, String type, String previous, String change, List<Usage> uses) {}
	record View(String source, String view, Instant synced, boolean stale, List<Column> columns) {}
	record Result(boolean metricsVisible, List<View> views) {}
	private record Origin(String source, String view, String column) {}
	private final Datasets datasets;
	private final Semantics semantics;
	private final Metadata meta;
	private final Warehouse warehouse;

	SourceInventory(Datasets datasets, Semantics semantics, Metadata meta, Warehouse warehouse) {
		this.datasets = datasets;
		this.semantics = semantics;
		this.meta = meta;
		this.warehouse = warehouse;
	}

	Result read(Actor actor) {
		actor.manage("data:manage");
		actor.require("data:read");
		var index = new HashMap<Origin,List<Usage>>();
		var metrics = actor.has("metric:read") ? semantics.library(actor) : null;
		var byModel = metrics == null ? Map.<String,List<Semantics.Release>>of() : metrics.executable()
			.collect(java.util.stream.Collectors.groupingBy(r -> r.spec().dataset() + "@" + r.spec().version()));
		var formulas = new HashMap<String,Semantics.Release>();
		if (metrics != null) {
			metrics.history().forEach(r -> formulas.put(r.key(), r));
			metrics.executable().forEach(r -> formulas.put(r.key(), r));
		}
		datasets.authorized(actor).forEach((ref, d) -> {
			var dependencies = new HashMap<String,Set<String>>();
			var all = new java.util.TreeSet<String>();
			for (var r : byModel.getOrDefault(ref, List.of())) {
				String label = r.spec().name() + " v" + r.version();
				all.add(label);
				trace(r, label, formulas, new HashSet<>(), dependencies);
			}
			add(index, d, "v" + ref.substring(ref.lastIndexOf('@') + 1), dependencies, List.copyOf(all));
		});
		for (var item : datasets.visible(actor)) {
			var d = item.body().draft();
			if (d != null && !d.equals(item.body().published())) add(index, d, "草稿", Map.of(), List.of());
		}
		var bindings = new HashMap<String,Warehouse.Binding>();
		warehouse.bindings(actor.tenant()).forEach(b -> bindings.put(b.key(), b));
		var plans = new HashMap<String,SourceWatch.Watch>();
		meta.list(actor.tenant(), SourceWatch.KIND, SourceWatch.Watch.class).forEach(w -> plans.put(w.id(), w.body()));
		var views = new ArrayList<View>();
		for (var src : datasets.sources(actor.tenant())) {
			var binding = bindings.get(src.body().binding());
			if (src.body().disabled() || binding == null) continue;
			var row = plans.get(src.id());
			var plan = row != null && row.sourceRevision() == src.revision() ? row : null;
			var columns = new LinkedHashMap<String,Map<String,Column>>();
			for (String view : binding.views()) columns.put(view, new TreeMap<>());
			if (plan != null) {
				var changes = new HashMap<String,SourceWatch.Delta>();
				plan.changes().forEach(c -> changes.put(c.column(), c));
				var names = new HashSet<>(plan.latest().keySet());
				names.addAll(changes.keySet());
				for (String name : names) {
					int dot = name.indexOf('.');
					if (dot < 1) continue;
					String view = name.substring(0, dot), column = name.substring(dot + 1);
					if (!columns.containsKey(view)) continue;
					var delta = changes.get(name);
					String kind = delta == null ? "" : delta.before() == null ? "新增" : delta.after() == null ? "移除" : "类型变化";
					columns.get(view).put(column, new Column(column, plan.latest().get(name), delta == null ? null : delta.before(), kind,
						index.getOrDefault(new Origin(src.id(), view, column), List.of())));
				}
			}
			columns.forEach((view, fields) -> views.add(new View(src.id(), view, plan == null ? null : plan.synced(),
				plan != null && plan.failures() > 0, List.copyOf(fields.values()))));
		}
		return new Result(metrics != null, views);
	}

	private static void trace(Semantics.Release release, String label, Map<String,Semantics.Release> formulas,
			Set<String> visited, Map<String,Set<String>> columns) {
		if (release == null || !visited.add(release.key())) return;
		var spec = release.spec();
		if (spec.field() != null) columns.computeIfAbsent(spec.field(), k -> new java.util.TreeSet<>()).add(label);
		for (var key : MetricFilters.keys(spec)) columns.computeIfAbsent(key, k -> new java.util.TreeSet<>()).add(label);
		trace(formulas.get(spec.left()), label, formulas, visited, columns);
		trace(formulas.get(spec.right()), label, formulas, visited, columns);
	}

	private static void add(Map<Origin,List<Usage>> index, Definition d, String version, Map<String,Set<String>> metrics, List<String> all) {
		var aliases = new HashMap<String,Origin>();
		if (d.join() != null) {
			var arms = ModelJoin.arms(d);
			for (var a : arms) {
				String src = a.source() == null ? d.source() : a.source();
				a.outputs().forEach((alias, col) -> aliases.put(alias, new Origin(src, a.view(), col)));
				var usage = new Usage(d.name(), version, "关联键", all);
				var parent = a.origin() == 0 ? null : arms.get(a.origin() - 1);
				for (var pair : a.pairs()) {
					var start = new Origin(parent == null ? d.source() : parent.source(), parent == null ? d.view() : parent.view(), pair.leftKey());
					index.computeIfAbsent(start, k -> new ArrayList<>()).add(usage);
					index.computeIfAbsent(new Origin(src, a.view(), pair.rightKey()), k -> new ArrayList<>()).add(usage);
				}
			}
		}
		var lineage = Calculations.lineage(d);
		for (var f : d.fields()) {
			var spec = d.preparation();
			boolean global = spec != null && spec.changesRows(f.key());
			var affected = global ? all : List.copyOf(metrics.getOrDefault(f.key(), Set.of()));
			var label = f.name() + (global ? " · 筛选或去重" : "");
			if (lineage.containsKey(f.key())) label = "计算 · " + label;
			for (var key : lineage.getOrDefault(f.key(), Set.of(f.key()))) {
				var origin = aliases.getOrDefault(key, new Origin(d.source(), d.view(), key));
				index.computeIfAbsent(origin, k -> new ArrayList<>()).add(new Usage(d.name(), version, label, affected));
				if (spec != null) for (var a : spec.append()) {
					var physical = a.mapping().getOrDefault(key, key);
					index.computeIfAbsent(new Origin(a.source(), a.view(), physical), k -> new ArrayList<>())
						.add(new Usage(d.name(), version, "追加 · " + label, affected));
				}
			}
		}
	}
}
