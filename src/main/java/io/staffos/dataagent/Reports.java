
package io.staffos.dataagent;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import io.staffos.dataagent.Explorer.Item;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class Scheduling {
}

@Service
class Reports {
	enum Cycle {
		DAY, WEEK, MONTH
	}

	record Template(String title, String metric, String group, String time, Cycle cycle, int threshold, Map<String, String> filters) {
		Template {
			if (filters == null) filters = Map.of();
		}

		Template(String title, String metric, String group, String time, Cycle cycle, int threshold) {
			this(title, metric, group, time, cycle, threshold, Map.of());
		}
	}

	record Subscription(Template template, boolean enabled, int hour) {
	}

	record Update(String id, int revision, Subscription subscription, String submission, Boolean remove) {
        Update(String id,int revision,Subscription subscription) {
            this(id,revision,subscription,null,false);
        }
	}

	record Input(Template template, String subscription, LocalDate due, Explorer.Query plan, String batch) {
		Input(Template template, String subscription, LocalDate due) {
			this(template, subscription, due, null,null);
		}
	}

	record Notice(String id, int revision, LocalDate due) {
	}

	record Directory(List<Asset<Subscription>> subscriptions, List<Notice> notices, boolean export, boolean subscribe) {
	}

	record Report(String title, String summary, List<String> evidence, boolean anomaly, Explorer.Result result) {
	}

	private final Metadata meta;
	private final Explorer explorer;
	private final Semantics semantics;
	private final Datasets datasets;
	private final Clock clock;

	Reports(Metadata meta, Explorer explorer, Semantics semantics, Datasets datasets, Clock clock) {
		this.meta = meta;
		this.explorer = explorer;
		this.semantics = semantics;
		this.datasets = datasets;
		this.clock = clock;
	}

	private Set<String> allowed(Actor a) {
		a.require("report:read");
		a.require("report:run");
		var lib = semantics.library(a);
		if (!lib.explore()) throw SalesScope.denied();
		return lib.executable().map(Semantics.Release::key).collect(Collectors.toSet());
	}

	Directory directory(Actor a) {
		var keys = allowed(a);
		var permitted = explorer.visibleQueries(a);
		var items = meta.personal(a, "subscription", Subscription.class).stream().filter(s -> {
			var template = s.body().template();
			var filters = template.filters();
			return keys.contains(template.metric())
				&& permitted.test(new Explorer.Query(template.metric(), List.of(template.group()), filters, template.time(), datasets.weekEnd().minusWeeks(1),
					datasets.weekEnd(), Explorer.Compare.NONE))
				&& (!filters.containsKey("region") || a.scope().regions().contains(filters.get("region")))
				&& (!filters.containsKey("channel") || a.scope().channels().contains(filters.get("channel")));
		}).toList();
		var notices = meta.notices(a).stream()
			.filter(n -> items.stream().anyMatch(s -> s.id().equals(n.id()) && s.revision() == n.revision() && s.body().enabled())).toList();
		return new Directory(items, notices, a.has("report:export"), a.has("report:subscribe"));
	}

	Asset<Subscription> subscribe(Actor a, Update update) {
		a.require("report:subscribe");
		allowed(a);
		if (update.id() != null && directory(a).subscriptions().stream().noneMatch(s -> s.id().equals(update.id()))) throw SalesScope.denied();
		if (Boolean.TRUE.equals(update.remove())) {
			if (update.id() == null) throw SalesPlan.invalid();
			var old = meta.require(a.tenant(), "subscription", update.id(), Subscription.class);
			if (old.owner() != a.uid()) throw SalesScope.denied();
			meta.save(a, "subscription", update.id(), update.revision(), null);
			return old;
		}
		var s = update.subscription();
		if (s == null || s.hour() < 0 || s.hour() > 23) throw SalesPlan.invalid();
		if (update.id() != null && meta.require(a.tenant(), "subscription", update.id(), Subscription.class).owner() != a.uid()) throw SalesScope.denied();
		if (s.enabled())
			run(a, new Input(s.template(), null, null));
		else {
			if (update.id() == null) throw SalesPlan.invalid();
			s = new Subscription(meta.require(a.tenant(), "subscription", update.id(), Subscription.class).body().template(), false, s.hour());
		}
		if (update.id() == null && update.submission() != null) {
			if (!update.submission().matches("[a-f0-9-]{36}") || update.revision() != 0) throw SalesPlan.invalid();
			String id = a.uid() + "-" + update.submission();
			Subscription value = s;
			return meta.atomic(() -> {
				meta.lockCatalog(a.tenant());
				var existing = meta.find(a.tenant(), "subscription", id, Subscription.class);
				if (existing.isPresent()) {
					if (existing.get().owner() != a.uid() || !existing.get().body().equals(value)) throw Metadata.conflict();
					return existing.get();
				}
				return meta.save(a, "subscription", id, 0, value);
			});
		}
		return meta.save(a, "subscription", update.id(), update.revision(), s);
	}

	// 定时器只写入待查阅通知，不保存登录凭据，不以后台账号查询业务数据。
	@Scheduled(fixedDelay = 60000, initialDelay = 5000)
	void deliver() {
		meta.deliver(LocalDate.now(clock), LocalTime.now(clock).getHour());
	}

	static LocalDate boundary(Cycle cycle, LocalDate date) {
		return switch (cycle) {
			case DAY -> date;
			case WEEK -> date.minusDays(date.getDayOfWeek().getValue() - 1L);
			case MONTH -> date.withDayOfMonth(1);
		};
	}

	private static String amount(BigDecimal value) {
		return value == null ? "无数据" : value.stripTrailingZeros().toPlainString();
	}

	Report run(Actor a, Input input) {
		var t = input.template();
		if (input.plan() != null) {
			if (t == null || input.subscription() != null || input.due() != null || !Datasets.label(t.title()) || t.threshold() < 1 || t.threshold() > 1000
				|| !java.util.Objects.equals(t.metric(), input.plan().metric())) throw SalesPlan.invalid();
			if (!allowed(a).contains(t.metric())) throw SalesScope.denied();
			var result = explorer.run(a, input.plan());
			if (input.batch() != null && !input.batch().equals(result.batch())) throw Metadata.conflict();
			return describe(t, result);
		}
		LocalDate asOf = datasets.today();
		if (input.subscription() != null) {
			var dir = directory(a);
			var sub = dir.subscriptions().stream().filter(s -> s.id().equals(input.subscription()) && s.body().enabled()).findFirst()
				.orElseThrow(SalesScope::denied);
			if (!dir.notices().contains(new Notice(sub.id(), sub.revision(), input.due()))) throw SalesScope.denied();
			t = sub.body().template();
			asOf = input.due();
		}
		if (t == null || !Datasets.label(t.title()) || t.time() == null || t.group() == null || t.cycle() == null || t.threshold() < 1 || t.threshold() > 1000)
			throw SalesPlan.invalid();
		if (!allowed(a).contains(t.metric())) throw SalesScope.denied();
		return describe(t, explorer.run(a, query(t, asOf)));
	}

	Explorer.Query query(Template t) {
		return query(t,datasets.today());
	}

	private Explorer.Query query(Template t, LocalDate asOf) {
		var end = boundary(t.cycle(), asOf);
		var start = switch (t.cycle()) {
			case DAY -> end.minusDays(1);
			case WEEK -> end.minusWeeks(1);
			case MONTH -> end.minusMonths(1);
		};
		return new Explorer.Query(t.metric(), List.of(t.group()), t.filters(), t.time(), start, end, Explorer.Compare.PREVIOUS);
	}

	private Report describe(Template t, Explorer.Result result) {
		var total = result.total();
		var unit = result.metric().spec().unit();
		boolean anomaly = total.growth() != null && total.growth().abs().compareTo(BigDecimal.valueOf(t.threshold())) >= 0;
		String summary = result.metric().spec().name() + "本期" + amount(total.value()) + "，对比期" + amount(total.prior()) + "，单位为" + unit + "。"
			+ (total.growth() == null ? "无可比增长率。" : "较对比期变化 " + amount(total.growth()) + "%。");
		var evidence = new ArrayList<String>();
		evidence.add(anomaly ? "变动幅度达到预设阈值 " + t.threshold() + "%，建议核对流水。" : total.growth() == null ? "缺少可比基数，未判断异常。" : "变动幅度低于 " + t.threshold() + "%。");
		boolean additive = result.policy().additive();
		evidence.add(result.policy().aggregation());
		var ordered = result.rows().stream().filter(row -> row.change() != null).sorted(Comparator.comparing((Item row) -> row.change().abs()).reversed())
			.toList();
		String prefix = additive ? "分组差额" : "分组变化（不可加总）";
		ordered.stream().limit(3).forEach(row -> evidence.add(prefix + " · " + String.join(" / ", row.labels()) + " " + amount(row.change()) + " " + unit));
		if (additive && total.change() != null && ordered.size() == result.rows().size() && ordered.size() > 3
			&& ordered.stream().map(Item::change).reduce(BigDecimal.ZERO,BigDecimal::add).compareTo(total.change())==0) {
			var rest = ordered.subList(3, ordered.size()).stream().map(Item::change).reduce(BigDecimal.ZERO, BigDecimal::add);
			evidence.add("其他分组差额 " + amount(rest) + " " + unit);
		}
		if (ordered.size() < result.rows().size()) evidence.add("部分分组缺少可比期，未对缺失值补零。");
		evidence.add("差额反映分组变化，业务原因需进一步核实。");
		var plan = result.query();
		evidence.add("数据版本 · " + result.dataset() + " v" + result.metric().spec().version() + " · " + (result.batch() == null ? "实时视图" : result.batch()));
		evidence.add("拆分字段 · " + (plan.groups().isEmpty() ? "合计" : String.join(" / ", plan.groups())));
		if (!plan.filters().isEmpty()) evidence.add("筛选条件 · " + plan.filters().entrySet().stream().sorted(Map.Entry.comparingByKey())
			.map(e -> e.getKey() + " = " + e.getValue()).collect(Collectors.joining("，")));
		if (result.prior() != null) evidence.add("对比区间 · " + result.prior().start() + " 至 " + result.prior().end().minusDays(1));
		return new Report(t.title(), summary, evidence, anomaly, result);
	}
}
