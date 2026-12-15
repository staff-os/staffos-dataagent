package io.staffos.dataagent;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Explorer.Interval;
import io.staffos.dataagent.Explorer.Query;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Table;

/** 仅在模型与字段权限校验后构造。提前缩小读入范围，最终聚合仍使用原始条件。 */
record ScanPlan(String time, List<Interval> ranges, Map<String,String> filters, Set<String> columns) {
	record Trial(String time, LocalDate start, LocalDate end, Explorer.Compare compare,
		Map<String,String> filters, List<String> columns) {}
	record Stage(String input, long rows, int columns, long bytes, long millis, int roles) {}
	record Report(String strategy, List<String> pushed, List<String> residual, List<Interval> ranges,
		List<Stage> stages, int selected, int available, long rows, long elapsedMillis, long countMillis) {}

	static ScanPlan validated(Actor actor, Definition d, Trial input) {
		var q = new Query(null, List.of(), input.filters()==null ? Map.of() : input.filters(),
			input.time(), input.start(), input.end(), input.compare());
		var prior = Explorer.validateRange(actor, d, q);
		var available = new LinkedHashSet<String>();
		for (var f : d.fields()) {
			available.add(f.key());
			if (f.key().equals(q.time()) && !"DATE".equalsIgnoreCase(f.type())
				|| q.filters().containsKey(f.key()) && !"text".equals(Federation.family(f.type()))) throw SalesPlan.invalid();
		}
		var keys = input.columns();
		if (keys != null && (keys.isEmpty() || keys.size()>available.size() || !available.containsAll(keys)
			|| keys.stream().distinct().count()!=keys.size())) throw SalesPlan.invalid();
		return of(q,prior,keys == null ? available : new LinkedHashSet<>(keys));
	}

	static ScanPlan metric(Query q, Explorer.Checked checked) {
		var keys = new LinkedHashSet<>(q.groups());
		for (var release : checked.tree().values()) {
			var spec = release.spec();
			if (spec.field()!=null) keys.add(spec.field());
			if (spec.filter()!=null) keys.add(spec.filter());
		}
		return of(q, checked.prior(), keys);
	}

	// 环比的相邻区间合并，一年前的离散日期用两个区间，避免把中间数月一起取回。
	static ScanPlan of(Query q, Interval prior, Set<String> keys) {
		var selected = new LinkedHashSet<>(keys);
		selected.addAll(q.filters().keySet());
		var ranges = new ArrayList<Interval>();
		if (q.time()!=null) {
			selected.add(q.time());
			LocalDate start = q.start();
			if (prior!=null) {
				if (prior.end().isBefore(start)) ranges.add(prior);
				else start = prior.start();
			}
			ranges.add(new Interval(start, q.end()));
		}
		return new ScanPlan(q.time(), List.copyOf(ranges), q.filters(), Set.copyOf(selected));
	}

	Definition project(Definition d) {
		return d.withFields(d.fields().stream().filter(f -> columns.contains(f.key())).toList());
	}

	// 不把维表条件提前到左关联前，也不把筛选移到去重或类型转换之前。
	ScanPlan main(Definition d) {
		var related = new java.util.HashSet<String>();
		if (d.join()!=null) ModelJoin.arms(d).forEach(a -> related.addAll(a.outputs().keySet()));
		var text = new java.util.TreeMap<String,String>();
		boolean date = false;
		if (d.preparation()==null) for (var field : d.fields()) {
			if (related.contains(field.key())) continue;
			if (field.key().equals(time) && "DATE".equalsIgnoreCase(field.type())) date = true;
			if (filters.containsKey(field.key()) && "text".equals(Federation.family(field.type())))
				text.put(field.key(),filters.get(field.key()));
		}
		return new ScanPlan(date ? time : null, date ? ranges : List.of(), text, columns);
	}

	List<String> predicates() {
		var keys = new ArrayList<>(filters.keySet().stream().sorted().toList());
		if (time!=null) keys.add(time);
		return keys;
	}

	String bind(Table table, Map<String,Object> params) {
		var where = new StringBuilder();
		int i = 0;
		for (var entry : filters.entrySet()) {
			String name = "scanFilter" + i++;
			where.append(" AND ").append(table.quote(entry.getKey())).append("=:").append(name);
			params.put(name, entry.getValue());
		}
		if (time!=null) {
			String key = table.quote(time);
			var terms = new ArrayList<String>();
			for (var span : ranges) {
				int n = terms.size();
				params.put("scanFrom"+n, java.sql.Date.valueOf(span.start()));
				params.put("scanTo"+n, java.sql.Date.valueOf(span.end()));
				terms.add("(" + key + ">=:scanFrom" + n + " AND " + key + "<:scanTo" + n + ")");
			}
			where.append(" AND (").append(String.join(" OR ",terms)).append(")");
		}
		return where.toString();
	}

	Report measure(Actor actor, Definition d, String strategy, List<Stage> stages, Table table, long started) {
		long begin = System.nanoTime();
		var args = new HashMap<>(ScopedView.parameters(actor));
		String sql = "SELECT COUNT(*) FROM " + table.name() + " WHERE " + ScopedView.scope("") + bind(table,args);
		long rows = QueryControl.fetch(table.jdbc(),sql,args,(rs,i) -> rs.getLong(1)).get(0);
		var pushed = switch (strategy) {
			case "CROSS" -> main(d).predicates();
			case "PREPARE" -> List.<String>of();
			default -> predicates();
		};
		var residual = predicates();
		residual.removeAll(pushed);
		long end = System.nanoTime();
		return new Report(strategy,pushed,residual,ranges,List.copyOf(stages),columns.size(),d.fields().size(),
			rows,(end-started)/1000000,(end-begin)/1000000);
	}
}
