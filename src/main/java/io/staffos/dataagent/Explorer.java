
package io.staffos.dataagent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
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

	record Result(Query query, Release metric, String dataset, String batch, Interval prior, Item total, List<Item> rows, MetricRules.Policy policy) {
	}

	record Bucket(boolean prior, boolean total, List<String> labels, BigDecimal value, Map<String, BigDecimal> components) {
	}

	private final Datasets datasets;
	private final Semantics semantics;
	private final SalesService sales;

	@org.springframework.beans.factory.annotation.Value("${dataagent.rollup:false}")
	private boolean rollup;
	@org.springframework.beans.factory.annotation.Value("${dataagent.ledger-window:true}")
	private boolean ledgerWindow;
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
		if (q == null || q.metric() == null) throw SalesPlan.invalid();
		var selected = semantics.select(actor,q.metric());
		return validateConditions(actor,q,new Checked(selected.metric(),selected.definition(),selected.tree(),null));
	}

	private Checked prepare(Actor actor, Query q, Release metric, Map<String, Release> tree) {
		var spec = metric.spec();
		var definition = datasets.published(actor, spec.dataset(), spec.version());
		if (!Semantics.hasFields(actor,definition,tree)) throw SalesScope.denied();
		return validateConditions(actor, q, new Checked(metric, definition, tree, null));
	}

	// 仅在同一请求内复用已经校验过的指标定义，每条历史记录仍单独检查筛选值与字段。
	java.util.function.Predicate<Query> visibleQueries(Actor actor) {
		Map<String, Checked> checked = new HashMap<>();
		return q -> {
			try {
				var previous = checked.get(q.metric());
				if (previous == null)
					checked.put(q.metric(), validate(actor, q));
				else
					validateConditions(actor, q, previous);
				return true;
			} catch (org.springframework.web.server.ResponseStatusException ex) {
				if (!ex.getStatusCode().is4xxClientError()) throw ex;
				return false;
			}
		};
	}

	private Checked validateConditions(Actor actor, Query q, Checked checked) {
		return new Checked(checked.metric(),checked.definition(),checked.tree(),validateRange(actor,checked.definition(),q));
	}

	static Interval validateRange(Actor actor, Datasets.Definition definition, Query q) {
		var dimensions = definition.fields().stream().filter(f -> f.role() == Role.DIMENSION || f.role() == Role.TIME).map(Warehouse.Field::key).toList();
		if (q.groups() == null || q.groups().size() > 2 || q.groups().stream().distinct().count() != q.groups().size() || q.filters() == null
			|| q.filters().size() > 8 || !dimensions.containsAll(q.groups()) || !dimensions.containsAll(q.filters().keySet())
			|| q.filters().values().stream().anyMatch(v -> !Datasets.label(v))) throw SalesPlan.invalid();
		var scope = actor.scope();
		if (q.filters().containsKey("region") && !scope.regions().contains(q.filters().get("region"))
			|| q.filters().containsKey("channel") && !scope.channels().contains(q.filters().get("channel"))) throw SalesScope.denied();
		if (q.time() != null || q.start() != null || q.end() != null) {
			if (q.start() == null || q.end() == null || q.start().getYear() < 1901 || q.end().getYear() > 2200 || !q.start().isBefore(q.end())
				|| q.end().isAfter(q.start().plusDays(366)) || definition.fields().stream().noneMatch(f -> f.role() == Role.TIME && f.key().equals(q.time())))
				throw SalesPlan.invalid();
		}
		var prior = previous(q);
		if (prior != null && !prior.start().isBefore(prior.end())) throw SalesPlan.invalid();
		return prior;
	}

	// 仅核对账本批次覆盖范围，待办列表不触发业务查询。
	java.util.function.Predicate<Query> readyForRetry(Actor actor) {
		try {
			var snapshot = sales.snapshot(actor.scope());
			return q -> {
				var period = previous(q);
				return q.time() == null || ("posted_day".equals(q.time()) && !q.start().isBefore(snapshot.previousStart())
					&& !q.end().isAfter(snapshot.endExclusive()) && (period == null || !period.start().isBefore(snapshot.previousStart())));
			};
		} catch (org.springframework.web.server.ResponseStatusException | org.springframework.dao.DataAccessException e) {
			return q -> false;
		}
	}

	Result run(Actor actor, Query q) {
		return run(actor, q, null);
	}

	// 每个分组同时保留各层计算值。所有贡献共用同一条查询的来源、筛选与对比期。
	Map<String, Result> components(Actor actor, Query query) {
		var values = new LinkedHashMap<String, Result>();
		run(actor, query, values);
		return values;
	}

	record Trial(String id, int revision, String group, Map<String, String> filters, String time, LocalDate start, LocalDate end) {
	}

	Map<String,Result> filterTrial(Actor actor, Query query, Release root, Map<String,Release> tree) {
		var checked = prepare(actor,query,root,tree);
		var values = new LinkedHashMap<String,Result>();
		executeChecked(actor,query,values,checked,false);
		return values;
	}

	record Comparison(Result draft, Result published, String reason) {
	}

	// 用临时版本号区分草稿，同源同版的生效口径合并到同一条聚合查询。试算不进入发布缓存。
	Comparison trial(Actor actor, Trial input) {
		if (input.id() == null || input.revision() < 1) throw SalesPlan.invalid();
		var item = semantics.trialDraft(actor, input.id(), input.revision());
		var s = item.draft();
		var draft = new Release(input.id(), 0, s, item.author(), 0, "");
		var active = item.active();
		String reason = "";
		if (active == null) reason = "首次发布，暂无生效口径";
		else if (semantics.library(actor).current().stream().noneMatch(r -> r.key().equals(active.key())))
			reason = "原口径或依赖不可用，仅试算草稿";
		else if (!active.spec().dataset().equals(s.dataset()) || active.spec().version() != s.version())
			reason = "数据集或版本已改变，不直接比较";
		else if (!active.spec().unit().equals(s.unit())) reason = "计量单位已改变，不直接比较";
		var query = new Query(draft.key(), input.group() == null ? List.of() : List.of(input.group()),
			input.filters(), input.time(), input.start(), input.end(), Compare.NONE);
		var tree = semantics.dependencies(actor, draft);
		if (reason.isEmpty()) tree.putAll(semantics.dependencies(actor, active));
		var checked = prepare(actor, query, draft, tree);
		var values = new LinkedHashMap<String, Result>();
		executeChecked(actor, query, values, checked, false);
		if (!item.equals(semantics.trialDraft(actor, input.id(), input.revision()))) throw Metadata.conflict();
		return new Comparison(values.get(draft.key()), reason.isEmpty() ? values.get(active.key()) : null, reason);
	}

	// 同一模型版本的新旧口径合并成一次读取。只接受已授权的查询，旧版不可执行时绝不解析它。
	Comparison compareWork(Actor actor, Query next, Query old, String reason) {
		var checked = validate(actor,next);
		var tree = new LinkedHashMap<>(checked.tree());
		if (old != null) {
			var original = validate(actor,old);
			if (!new Query(old.metric(),next.groups(),next.filters(),next.time(),next.start(),next.end(),next.compare()).equals(old)
				|| !original.definition().equals(checked.definition())) throw Metadata.conflict();
			tree.putAll(original.tree());
		}
		var all = new Checked(checked.metric(),checked.definition(),tree,checked.prior());
		var results = new LinkedHashMap<String,Result>();
		var current = executeChecked(actor,next,results,all,false);
		return new Comparison(current,old == null ? null : results.get(old.metric()),reason);
	}

	private Result run(Actor actor, Query q, Map<String, Result> components) {
		return executeChecked(actor, q, components, validate(actor, q), false);
	}

	record Proof(String key, String name, String meaning, String unit, Op op, String left, String right, String field) {
	}

	record Verification(Result result, List<Proof> lineage, Map<String, String> names, java.time.Instant checkedAt) {
	}

	// 复核只接受原有查询协议，按当前身份直读来源。保留已核准字段的业务名称，不返回连接配置。
	Verification verify(Actor actor, Query query) {
		actor.require("explore:verify");
		actor.require("data:read");
		actor.require("metric:read");
		var checked = validate(actor, query);
		var result = executeChecked(actor, query, null, checked, true);
		var names = checked.definition().fields().stream().collect(Collectors.toMap(Warehouse.Field::key, Warehouse.Field::name));
		var lineage = checked.tree().values().stream().map(r -> {
			var spec = r.spec();
			return new Proof(r.key(), spec.name(), spec.meaning(), spec.unit(), spec.op(), spec.left(), spec.right(),
				spec.field() == null ? null : names.get(spec.field()));
		}).toList();
		if (!checked.metric().equals(semantics.active(actor, query.metric()))) throw Metadata.conflict();
		return new Verification(result, lineage, names, java.time.Instant.now());
	}

	private Result executeChecked(Actor actor, Query q, Map<String, Result> components, Checked checked, boolean direct) {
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
		java.util.function.Supplier<Result> live = () -> {
			boolean sumsOnly = tree.values().stream().allMatch(r -> MetricFilters.canUseSums(r.spec(),definition.fields()));
			java.util.function.BiFunction<Table, String, Result> calculate = (table, batch) -> {
				var args = new HashMap<>(ScopedView.parameters(actor));
				String where = " WHERE " + ScopedView.scope("");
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
				boolean summarized = !direct && rollup && ledger && Semantics.SALES.contains(metric);
				var conditions = where;
				java.util.function.Supplier<Result> compute = () -> {
					var buckets = ledgerWindow && ledger && !rollup && !direct && components == null
						&& LedgerWindow.eligible(actor, table, snapshot, q, checked)
						? cache.ledger.execute(actor, table, snapshot, q, checked, conditions, args)
						: execute(table, q, prior, tree, conditions, args, summarized, components != null, definition);
					var policies = MetricRules.policies(definition,tree);
					if (components != null) {
						for (var r : tree.values()) {
							var input = new Query(r.key(), q.groups(), q.filters(), q.time(), q.start(), q.end(), q.compare());
							components.put(r.key(), result(input, r, definition.name(), ledger ? snapshot.batch() : batch, prior, buckets, policies.get(r.key())));
						}
						return components.get(q.metric());
					}
					return result(q, metric, definition.name(), ledger ? snapshot.batch() : batch, prior, buckets, policies.get(metric.key()));
				};
				return components != null || batch == null ? compute.get() : cache.lookup(new ResultCache.Key(actor, q, metric, definition, null, batch), compute);
			};
			var plan = ScanPlan.metric(q, checked);
			if (direct) return datasets.scan(actor, definition, plan, null, table -> calculate.apply(table, null));
			return datasets.query(actor, spec.dataset(), spec.version(), definition, sumsOnly, plan, calculate);
		};
		var cached = direct || components != null ? live.get() : cache.lookup(new ResultCache.Key(actor, q, metric, definition, snapshot, null), live);
		if (ledger && !snapshot.equals(sales.snapshot(scope))) throw Metadata.conflict();
		datasets.published(actor, spec.dataset(), spec.version());
		semantics.confirm(actor,tree);
		return cached;
	}

	private static List<Bucket> execute(Table table, Query q, Interval prior, Map<String, Release> tree, String where, Map<String, Object> args,
		boolean summarized, boolean keepComponents, Datasets.Definition definition) {
		var columns = definition.fields().stream().collect(Collectors.toMap(Warehouse.Field::key,f -> f));
		boolean hive = table.engine() == Warehouse.Engine.HIVE;
		boolean clickhouse = table.engine() == Warehouse.Engine.CLICKHOUSE;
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
			if (s.filtered()) {
				String condition = MetricFilters.sql(s,table,columns,args,formulas.size());
				column = "CASE WHEN " + condition + " THEN " + column + " END";
			}
			String agg = s.op() == Op.DISTINCT ? (clickhouse ? "uniqExact(" + column + ")" : "COUNT(DISTINCT " + column + ")")
				: aggregate(s.op(), column, clickhouse);
			if (summarized && s.op() == Op.COUNT) agg = "COALESCE(SUM(" + column + "),0)";
			if (s.op() == Op.SUM && s.filtered()) agg = "COALESCE(" + agg + ",0)";
			formulas.add(agg + " AS v" + formulas.size());
		}
		String fields = String.join(",", formulas);
		String keys = q.groups().stream().map(table::quote).collect(Collectors.joining(","));
		String padding = "NULL,".repeat(q.groups().size());
		String groupFields = keys;
		if (hive || clickhouse) {
			// Hive 的 UNION 要求列名一致，外层 LIMIT 统一作用于合计和所有分组。
			var names = new ArrayList<String>();
			var empty = new ArrayList<String>();
			for (int i = 0; i < q.groups().size(); i++) {
				String key = table.quote(q.groups().get(i));
				names.add((hive ? "CAST(" + key + " AS STRING)" : key) + " AS g" + i);
				empty.add((hive ? "CAST(NULL AS STRING)" : "NULL") + " AS g" + i + ",");
			}
			padding = String.join("", empty);
			groupFields = String.join(",", names);
		}
		var statements = new ArrayList<String>();
		// 合计和每组独立聚合，避免把均值、比例或去重计数直接相加。
		for (int p = 0; p <= (prior == null ? 0 : 1); p++) {
			String condition = where;
			if (q.time() != null) {
				args.put("start" + p, boundary(p == 0 ? q.start() : prior.start(), hive));
				args.put("end" + p, boundary(p == 0 ? q.end() : prior.end(), hive));
				String day = table.quote(q.time());
				condition += " AND " + day + ">=:start" + p + " AND " + day + "<:end" + p;
			}
			String from = " FROM " + (summarized ? "sales_rollup_v" : table.name()) + condition;
			statements.add("SELECT " + p + " AS period_no,1 AS is_total," + padding + fields + from + " HAVING COUNT(*)>0");
			if (!keys.isEmpty()) statements.add("SELECT " + p + " AS period_no,0 AS is_total," + groupFields + "," + fields + from + " GROUP BY " + keys);
		}
		String union = String.join(" UNION ALL ", statements);
		String sql = (hive || clickhouse ? "SELECT * FROM (" + union + ") scoped_buckets" : union) + " LIMIT 1003";
		List<Bucket> rows = QueryControl.fetch(table.jdbc(), sql, args, (rs, index) -> {
			boolean total = rs.getInt(2) == 1;
			var labels = new ArrayList<String>();
			if (!total) for (int i = 0; i < q.groups().size(); i++)
				labels.add(rs.getString(3 + i));
			var values = new HashMap<String, BigDecimal>();
			int pos = 3 + q.groups().size();
			BigDecimal value = null;
			for (var release : tree.values()) {
				var s = release.spec();
				value = s.op().composite() ? calculate(s.op(), values.get(s.left()), values.get(s.right())) : aggregateValue(rs, pos++, hive);
				values.put(release.key(), value);
			}
			return new Bucket(rs.getInt(1) == 1, total, labels, value, keepComponents ? values : null);
		});
		if (rows.size() > 1002) throw SalesPlan.invalid();
		return rows;
	}

	private static String aggregate(Op op, String column, boolean clickhouse) {
		if (clickhouse && op != Op.COUNT) return op.name().toLowerCase(java.util.Locale.ROOT) + "OrNull(" + column + ")";
		return op.name() + "(" + column + ")";
	}

	private static Object boundary(LocalDate day, boolean hive) {
		return hive ? new org.springframework.jdbc.core.SqlParameterValue(java.sql.Types.DATE, java.sql.Date.valueOf(day)) : day;
	}

	static BigDecimal aggregateValue(ResultSet rows, int index, boolean hive) throws SQLException {
		if (!hive) return rows.getBigDecimal(index);
		// Hive JDBC 不能用 getBigDecimal 读取 BIGINT 聚合值。
		String value = rows.getString(index);
		try {
			return value == null ? null : new BigDecimal(value);
		} catch (NumberFormatException e) {
			throw new SQLException("Hive 聚合结果不是有效数值", e);
		}
	}

	static BigDecimal calculate(Op op, BigDecimal a, BigDecimal b) {
		if (a == null || b == null) return null;
		return switch (op) {
			case ADD -> a.add(b);
			case SUBTRACT -> a.subtract(b);
			case MULTIPLY -> {
				var product = a.multiply(b).setScale(6, RoundingMode.HALF_UP);
				if (product.precision() > 38) throw SalesPlan.invalid();
				yield product;
			}
			case DIVIDE, PERCENT -> b.signum() == 0 ? null : (op == Op.PERCENT ? a.movePointRight(2) : a).divide(b, 6, RoundingMode.HALF_UP);
			default -> throw SalesPlan.invalid();
		};
	}

	private static Item item(List<String> labels, BigDecimal[] values, BigDecimal total, Integer rank) {
		var delta = calculate(Op.SUBTRACT, values[0], values[1]);
		var growth = values[1] == null || values[1].signum() <= 0 ? null : calculate(Op.PERCENT, delta, values[1]);
		return new Item(labels, values[0], values[1], delta, growth, calculate(Op.PERCENT, values[0], total), rank);
	}

	private static Result result(Query query, Release metric, String dataset, String batch, Interval prior, List<Bucket> buckets, MetricRules.Policy policy) {
		var groups = new LinkedHashMap<List<String>, BigDecimal[]>();
		var totals = new BigDecimal[2];
		for (var row : buckets) {
			var values = row.total() ? totals : groups.computeIfAbsent(row.labels(), k -> new BigDecimal[2]);
			values[row.prior() ? 1 : 0] = row.components() == null ? row.value() : row.components().get(metric.key());
		}
		if (groups.size() > 500) throw SalesPlan.invalid();
		var ranked = groups.values().stream().map(v -> v[0]).filter(Objects::nonNull).sorted(Comparator.reverseOrder()).toList();
		// 分组存在空值时复核合计，不能把缺项误解成占比为零。
		boolean share = policy.additive() && totals[0] != null && totals[0].signum() > 0
			&& ranked.stream().reduce(BigDecimal.ZERO, BigDecimal::add).compareTo(totals[0]) == 0;
		var rows = new ArrayList<Item>();
		groups.forEach((labels, values) -> {
			Integer rank = values[0] == null ? null : 1 + (int) ranked.stream().filter(v -> v.compareTo(values[0]) > 0).count();
			rows.add(item(labels, values, share ? totals[0] : null, rank));
		});
		rows.sort(Comparator.comparing(Item::rank, Comparator.nullsLast(Integer::compareTo)).thenComparing(i -> i.labels().toString()));
		return new Result(query, metric, dataset, batch, prior, item(List.of(), totals, null, null), rows, policy);
	}
}
