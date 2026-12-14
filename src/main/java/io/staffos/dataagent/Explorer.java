package io.staffos.dataagent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import io.staffos.dataagent.Semantics.Op;
import io.staffos.dataagent.Semantics.Release;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Role;
import io.staffos.dataagent.Warehouse.Table;

@Service
class Explorer {
	enum Compare {
		NONE, PREVIOUS, YEAR
	}

	record Query(String metric, List<String> groups, Map<String, String> filters, String time, LocalDate start, LocalDate end, Compare compare) {
	}

	record Interval(LocalDate start, LocalDate end) {
	}

	record Item(List<String> labels, BigDecimal value, BigDecimal prior, BigDecimal change, BigDecimal growth, BigDecimal share, Integer rank) {
	}

	record Result(Query query, Release metric, String dataset, String batch, Interval prior, Item total, List<Item> rows) {
	}

	private record Bucket(boolean prior, boolean total, List<String> labels, BigDecimal value) {
	}

	private final Datasets datasets;
	private final Semantics semantics;
	private final SalesService sales;

	@org.springframework.beans.factory.annotation.Value("${dataagent.rollup:false}")
	private boolean rollup;
	private final ResultCache cache;

	Explorer(Datasets datasets, Semantics semantics, SalesService sales, ResultCache cache) {
		this.cache = cache;
		this.datasets = datasets;
		this.semantics = semantics;
		this.sales = sales;
	}

	private static Interval previous(Query q) {
		if (q.compare() == null || q.compare() == Compare.NONE) return null;
		if (q.start() == null) throw SalesPlan.invalid();
		if (q.compare() == Compare.YEAR) return new Interval(q.start().minusYears(1), q.end().minusYears(1));
		return new Interval(q.start().minusDays(ChronoUnit.DAYS.between(q.start(), q.end())), q.start());
	}

	record Checked(Release metric, Datasets.Definition definition, Map<String, Release> tree, Interval prior) {
	}

	Checked validate(Actor actor, Query q) {
		actor.require("explore:run");
		if (!actor.scope().canQuery()) throw SalesScope.denied();
		var metric = semantics.active(actor, q.metric());
		var spec = metric.spec();
		var definition = datasets.published(actor, spec.dataset(), spec.version());
		var tree = semantics.dependencies(actor, metric);
		var dimensions = definition.fields().stream().filter(f -> f.role() == Role.DIMENSION || f.role() == Role.TIME)
			.map(Warehouse.Field::key).toList();
		if (q.groups() == null || q.groups().size() > 2 || q.groups().stream().distinct().count() != q.groups().size()
			|| q.filters() == null || q.filters().size() > 8 || !dimensions.containsAll(q.groups()) || !dimensions.containsAll(q.filters().keySet())
			|| q.filters().values().stream().anyMatch(v -> !Datasets.label(v))) throw SalesPlan.invalid();
		var scope = actor.scope();
		if (q.filters().containsKey("region") && !scope.regions().contains(q.filters().get("region"))
			|| q.filters().containsKey("channel") && !scope.channels().contains(q.filters().get("channel"))) throw SalesScope.denied();
		if (q.time() != null || q.start() != null || q.end() != null) {
			if (q.start() == null || q.end() == null || q.start().getYear() < 1901 || q.end().getYear() > 2200
				|| !q.start().isBefore(q.end()) || q.end().isAfter(q.start().plusDays(366))
				|| definition.fields().stream().noneMatch(f -> f.role() == Role.TIME && f.key().equals(q.time()))) throw SalesPlan.invalid();
		}
		var prior = previous(q);
		if (prior != null && !prior.start().isBefore(prior.end())) throw SalesPlan.invalid();
		return new Checked(metric, definition, tree, prior);
	}

	Result run(Actor actor, Query q) {
		var checked = validate(actor, q);
		var metric = checked.metric();
		var spec = metric.spec();
		var definition = checked.definition();
		var tree = checked.tree();
		var prior = checked.prior();
		var scope = actor.scope();
		boolean ledger = "ledger".equals(datasets.source(actor.tenant(), definition.source()).binding());
		var snapshot = ledger ? sales.snapshot(scope) : null;
		if (ledger && q.time() != null && (!"posted_day".equals(q.time()) || q.start().isBefore(snapshot.previousStart())
			|| q.end().isAfter(snapshot.endExclusive()) || prior != null && prior.start().isBefore(snapshot.previousStart()))) throw Metadata.conflict();
		var cached = cache.lookup(new ResultCache.Key(actor, q, metric, definition, snapshot), () -> {
			var buckets = datasets.use(actor.tenant(), definition, table -> {
				var args = new HashMap<String, Object>();
				args.put("tenant", actor.tenant());
				args.put("regions", scope.regions());
				args.put("channels", scope.channels());
				String where = " WHERE tenant_id=:tenant AND region IN (:regions) AND channel IN (:channels)";
				if (ledger) {
					args.put("batch", snapshot.batch());
					args.put("fromDay", snapshot.previousStart());
					args.put("untilDay", snapshot.endExclusive());
					where += " AND batch_id=:batch AND state='SUCCESS' AND kind IN ('PAY','REFUND') AND posted_day>=:fromDay AND posted_day<:untilDay";
				}
				for (var filter : q.filters().entrySet()) {
					String key = "filter" + args.size();
					args.put(key, filter.getValue());
					where += " AND " + table.quote(filter.getKey()) + "=:" + key;
				}
				boolean summarized = rollup && ledger && Semantics.SALES.contains(metric);
				return execute(table, q, prior, tree, where, args, summarized);
			});
			return result(q, metric, definition.name(), ledger ? snapshot.batch() : null, prior, buckets);
		});
		if (ledger && !snapshot.equals(sales.snapshot(scope))) throw Metadata.conflict();
		datasets.published(actor, spec.dataset(), spec.version());
		return cached;
	}

	private static List<Bucket> execute(Table table, Query q, Interval prior, Map<String, Release> tree, String where, Map<String, Object> args, boolean summarized) {
		var formulas = new ArrayList<String>();
		for (var r : tree.values()) {
			var s = r.spec();
			if (s.op().composite()) continue;
			String column = summarized ? switch (s.op()) {
				case COUNT -> "event_count";
				case MIN -> "min_cents";
				case MAX -> "max_cents";
				case SUM -> "total_cents";
				default -> throw SalesPlan.invalid();
			} : table.quote(s.field());
			if (s.filter() != null) {
				String key = "cond" + formulas.size();
				args.put(key, s.equalsValue());
				column = "CASE WHEN " + table.quote(s.filter()) + "=:" + key + " THEN " + column + " END";
			}
			String agg = s.op() == Op.DISTINCT ? "COUNT(DISTINCT " + column + ")" : s.op().name() + "(" + column + ")";
			if (summarized && s.op() == Op.COUNT) agg = "COALESCE(SUM(" + column + "),0)";
			if (s.op() == Op.SUM && s.filter() != null) agg = "COALESCE(" + agg + ",0)";
			formulas.add(agg + " AS v" + formulas.size());
		}
		String fields = String.join(",", formulas);
		String keys = q.groups().stream().map(table::quote).collect(Collectors.joining(","));
		var statements = new ArrayList<String>();
		// 合计和每组独立聚合，避免把均值、比例或去重计数直接相加。
		for (int p = 0; p <= (prior == null ? 0 : 1); p++) {
			String condition = where;
			if (q.time() != null) {
				args.put("start" + p, p == 0 ? q.start() : prior.start());
				args.put("end" + p, p == 0 ? q.end() : prior.end());
				String day = table.quote(q.time());
				condition += " AND " + day + ">=:start" + p + " AND " + day + "<:end" + p;
			}
			String from = " FROM " + (summarized ? "sales_rollup_v" : table.name()) + condition;
			String padding = "NULL,".repeat(q.groups().size());
			statements.add("SELECT " + p + " AS period_no,1 AS is_total," + padding + fields + from + " HAVING COUNT(*)>0");
			if (!keys.isEmpty()) statements.add("SELECT " + p + ",0," + keys + "," + fields + from + " GROUP BY " + keys);
		}
		List<Bucket> rows = QueryControl.fetch(table.jdbc(), String.join(" UNION ALL ", statements) + " LIMIT 1003", args, (rs, index) -> {
			boolean total = rs.getInt(2) == 1;
			var labels = new ArrayList<String>();
			if (!total) for (int i = 0; i < q.groups().size(); i++) labels.add(rs.getString(3 + i));
			var values = new HashMap<String, BigDecimal>();
			int pos = 3 + q.groups().size();
			BigDecimal value = null;
			for (var release : tree.values()) {
				var s = release.spec();
				value = s.op().composite() ? calculate(s.op(), values.get(s.left()), values.get(s.right())) : rs.getBigDecimal(pos++);
				values.put(release.key(), value);
			}
			return new Bucket(rs.getInt(1) == 1, total, labels, value);
		});
		if (rows.size() > 1002) throw SalesPlan.invalid();
		return rows;
	}

	static BigDecimal calculate(Op op, BigDecimal a, BigDecimal b) {
		if (a == null || b == null) return null;
		return switch (op) {
			case ADD -> a.add(b);
			case SUBTRACT -> a.subtract(b);
			case DIVIDE, PERCENT -> b.signum() == 0 ? null : (op == Op.PERCENT ? a.movePointRight(2) : a).divide(b, 6, RoundingMode.HALF_UP);
			default -> throw SalesPlan.invalid();
		};
	}

	private static Item item(List<String> labels, BigDecimal[] values, BigDecimal total, Integer rank) {
		var delta = calculate(Op.SUBTRACT, values[0], values[1]);
		var growth = values[1] == null || values[1].signum() <= 0 ? null : calculate(Op.PERCENT, delta, values[1]);
		return new Item(labels, values[0], values[1], delta, growth, calculate(Op.PERCENT, values[0], total), rank);
	}

	private static Result result(Query query, Release metric, String dataset, String batch, Interval prior, List<Bucket> buckets) {
		var groups = new LinkedHashMap<List<String>, BigDecimal[]>();
		var totals = new BigDecimal[2];
		for (var row : buckets) {
			var values = row.total() ? totals : groups.computeIfAbsent(row.labels(), k -> new BigDecimal[2]);
			values[row.prior() ? 1 : 0] = row.value();
		}
		if (groups.size() > 500) throw SalesPlan.invalid();
		var ranked = groups.values().stream().map(v -> v[0]).filter(Objects::nonNull).sorted(Comparator.reverseOrder()).toList();
		boolean additive = switch (metric.spec().op()) {
			case COUNT, SUM -> true;
			default -> "NET".equals(metric.code());
		};
		var rows = new ArrayList<Item>();
		groups.forEach((labels, values) -> {
			Integer rank = values[0] == null ? null : 1 + (int) ranked.stream().filter(v -> v.compareTo(values[0]) > 0).count();
			rows.add(item(labels, values, additive ? totals[0] : null, rank));
		});
		rows.sort(Comparator.comparing(Item::rank, Comparator.nullsLast(Integer::compareTo)).thenComparing(i -> i.labels().toString()));
		return new Result(query, metric, dataset, batch, prior, item(List.of(), totals, null, null), rows);
	}
}
