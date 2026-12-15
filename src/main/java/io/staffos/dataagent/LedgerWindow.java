package io.staffos.dataagent;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

import io.staffos.dataagent.Explorer.Bucket;
import io.staffos.dataagent.Explorer.Checked;
import io.staffos.dataagent.Explorer.Query;
import io.staffos.dataagent.SalesService.Snapshot;
import io.staffos.dataagent.Semantics.Release;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Engine;
import io.staffos.dataagent.Warehouse.Table;

/** 按账号和不可变完整批次合并读取。只缓存已授权的日汇总，不保存明细或跨账号复用。 */
final class LedgerWindow {
	private static final int MAX_ROWS = 1024;
	private static final int MAX_WINDOWS = 64;
	private static final long TTL = Duration.ofMinutes(5).toNanos();
	private static final List<String> DIMENSIONS = List.of("posted_day", "region", "channel", "kind");
	private static final String SQL = """
		SELECT posted_day, region, channel, kind,
		       SUM(amount_cents), COUNT(amount_cents), MIN(amount_cents), MAX(amount_cents)
		FROM sales_event_v
		""";

	private record Key(Actor actor, Snapshot batch, Datasets.Definition definition, Map<String, String> filters) {}
	private record Entry(long at, List<Daily> days) {}
	private record Group(boolean prior, boolean total, List<String> labels) {}

	record Daily(LocalDate date, String region, String channel, String kind,
			BigDecimal sum, BigDecimal count, BigDecimal min, BigDecimal max) {
		String label(String key) {
			return switch (key) {
				case "posted_day" -> date.toString();
				case "region" -> region;
				case "channel" -> channel;
				case "kind" -> kind;
				default -> throw SalesPlan.invalid();
			};
		}
	}

	private final Map<Key, Entry> windows = new LinkedHashMap<>(32, 0.75f, true);
	private final LongAdder scans = new LongAdder();
	private final LongAdder reused = new LongAdder();

	static boolean eligible(Actor actor, Table table, Snapshot batch, Query q, Checked checked) {
		if (batch == null || table.engine() != Engine.POSTGRESQL || !"sales_event_v".equals(table.name())
			|| !Semantics.SALES.contains(checked.metric()) || !Datasets.allColumns(actor)
			|| !DIMENSIONS.containsAll(q.groups()) || !List.of("region", "channel").containsAll(q.filters().keySet())) return false;
		var keys = checked.definition().fields().stream().map(Warehouse.Field::key).toList();
		if (!keys.containsAll(DIMENSIONS) || !keys.contains("amount_cents")
			|| checked.definition().fields().stream().noneMatch(f -> f.key().equals("posted_day") && f.type().equalsIgnoreCase("date")))
			return false;
		// 只对覆盖整批的查询启用。短日期范围不为缓存而额外读数。
		if (q.time() != null && !(q.end().equals(batch.endExclusive())
			&& (q.start().equals(batch.previousStart()) && checked.prior() == null
				|| q.start().equals(batch.currentStart()) && checked.prior() != null
				&& checked.prior().start().equals(batch.previousStart()) && checked.prior().end().equals(q.start()))))
			return false;
		int regions = q.filters().containsKey("region") ? 1 : actor.scope().regions().size();
		int channels = q.filters().containsKey("channel") ? 1 : actor.scope().channels().size();
		return regions * channels * 14 * 2 <= MAX_ROWS;
	}

	List<Bucket> execute(Actor actor, Table table, Snapshot batch, Query q, Checked checked, String where, Map<String, Object> params) {
		QueryControl.checkpoint();
		var key = new Key(actor, batch, checked.definition(), Map.copyOf(q.filters()));
		var days = recent(key);
		if (days == null) {
			scans.increment();
			var sql = SQL + where + " GROUP BY posted_day, region, channel, kind LIMIT " + (MAX_ROWS + 1);
			days = QueryControl.fetch(table.jdbc(), sql, params, (rs, n) -> new Daily(rs.getDate(1).toLocalDate(),
				rs.getString(2), rs.getString(3), rs.getString(4), rs.getBigDecimal(5), rs.getBigDecimal(6),
				rs.getBigDecimal(7), rs.getBigDecimal(8)));
			if (days.size() > MAX_ROWS) throw SalesPlan.invalid();
			QueryControl.checkpoint();
			remember(key, days);
		} else reused.increment();
		return aggregate(q, checked.tree(), days);
	}

	private synchronized List<Daily> recent(Key key) {
		var entry = windows.get(key);
		if (entry == null) return null;
		if (System.nanoTime() - entry.at() < TTL) return entry.days();
		windows.remove(key);
		return null;
	}

	private synchronized void remember(Key key, List<Daily> days) {
		windows.put(key, new Entry(System.nanoTime(), List.copyOf(days)));
		if (windows.size() > MAX_WINDOWS) windows.remove(windows.keySet().iterator().next());
	}

	synchronized Map<String, Long> stats() {
		return Map.of("windows", (long) windows.size(), "scans", scans.sum(), "reused", reused.sum());
	}

	static List<Bucket> aggregate(Query q, Map<String, Release> tree, List<Daily> days) {
		var groups = new LinkedHashMap<Group, Totals>();
		for (var day : days) {
			boolean previous = q.start() != null && day.date().isBefore(q.start());
			groups.computeIfAbsent(new Group(previous, true, List.of()), key -> new Totals()).add(day);
			if (!q.groups().isEmpty()) {
				var labels = q.groups().stream().map(day::label).toList();
				groups.computeIfAbsent(new Group(previous, false, labels), key -> new Totals()).add(day);
			}
		}
		var result = new ArrayList<Bucket>();
		groups.forEach((group, totals) -> result.add(new Bucket(group.prior(), group.total(), group.labels(),
			totals.value(tree, q.metric()), null)));
		return result;
	}

	// 分别合并收款、退款的可加项，再按正式口径重算净额、比率和笔均。无流水保持空值。
	private static final class Totals {
		private BigDecimal paid = BigDecimal.ZERO, refund = BigDecimal.ZERO;
		private BigDecimal payments = BigDecimal.ZERO, returns = BigDecimal.ZERO;
		private BigDecimal min, max;

		void add(Daily day) {
			if ("PAY".equals(day.kind())) {
				if (day.sum() != null) paid = paid.add(day.sum());
				payments = payments.add(day.count());
				if (day.min() != null && (min == null || min.compareTo(day.min()) > 0)) min = day.min();
				if (day.max() != null && (max == null || max.compareTo(day.max()) < 0)) max = day.max();
			} else if ("REFUND".equals(day.kind())) {
				if (day.sum() != null) refund = refund.add(day.sum());
				returns = returns.add(day.count());
			} else throw SalesPlan.invalid();
		}

		BigDecimal value(Map<String, Release> tree, String key) {
			var values = new HashMap<String, BigDecimal>();
			for (var release : tree.values()) {
				var spec = release.spec();
				var result = spec.op().composite()
					? Explorer.calculate(spec.op(), values.get(spec.left()), values.get(spec.right()))
					: switch (spec.op()) {
						case SUM -> "PAY".equals(spec.equalsValue()) ? paid : refund;
						case COUNT -> "PAY".equals(spec.equalsValue()) ? payments : returns;
						case MIN -> min;
						case MAX -> max;
						default -> throw SalesPlan.invalid();
					};
				values.put(release.key(), result);
			}
			return values.get(key);
		}
	}
}
