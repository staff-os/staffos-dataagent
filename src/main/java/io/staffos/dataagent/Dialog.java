
package io.staffos.dataagent;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import io.staffos.dataagent.DialogModel.Intent;
import io.staffos.dataagent.DialogModel.Options;
import io.staffos.dataagent.DialogModel.Period;
import io.staffos.dataagent.DialogModel.Word;
import io.staffos.dataagent.Explorer.Compare;
import io.staffos.dataagent.Explorer.Query;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.Semantics.Release;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;

@Service
class Dialog {
	record Context(Query query, String batch) {
	}

	record Ask(String dataset, int version, String question, String parent, Context context) {
	}

	record Turn(String dataset, int version, String parent, String title, Intent intent, Query query, String batch, Instant created, String rating) {
	}

	record Feedback(String id, int revision, String rating) {
	}

	record History(List<Asset<Turn>> recent, boolean rate, boolean model, boolean teach, List<String> regions, List<String> channels) {
	}

	record Reply(Asset<Turn> turn, String clarify, Explorer.Result result, String chart, List<String> suggestions, Vocabulary.Citation citation) {
	}

	private final Semantics semantics;
	private final Datasets datasets;
	private final Explorer explorer;
	private final DialogModel model;
	private final QuestionPlanner planner;
	private final Metadata meta;
	private final Vocabulary vocabulary;
	private final QuestionScope questions;

	Dialog(Semantics semantics, Datasets datasets, Explorer explorer, DialogModel model, QuestionPlanner planner, Metadata meta, Vocabulary vocabulary,
			QuestionScope questions) {
		this.questions = questions;
		this.vocabulary = vocabulary;
		this.semantics = semantics;
		this.datasets = datasets;
		this.explorer = explorer;
		this.model = model;
		this.planner = planner;
		this.meta = meta;
	}

	private Set<String> allowed(Actor a) {
		a.require("data:read");
		a.require("chat:history");
		a.require("chat:plan");
		if (!a.scope().canAsk()) throw SalesScope.denied();
		var lib = semantics.library(a);
		if (!lib.explore()) throw SalesScope.denied();
		return lib.executable().map(Release::key).collect(Collectors.toSet());
	}

	private static boolean visible(Actor a, Asset<Turn> asset, Set<String> keys) {
		var t = asset.body();
		return asset.owner() == a.uid() && keys.contains(t.query().metric())
			&& (t.intent().region() == null || a.scope().visibleRegions().contains(t.intent().region()))
			&& (t.intent().channel() == null || a.scope().visibleChannels().contains(t.intent().channel()));
	}

	History history(Actor a) {
		var keys = allowed(a);
		return new History(meta.personal(a, "dialog", Turn.class).stream().filter(t -> visible(a, t, keys)).limit(40).toList(), a.has("run:rate"),
			planner.enabled(), a.has("guide:read") && a.has("guide:submit"), a.scope().visibleRegions(), a.scope().visibleChannels());
	}

	Asset<Turn> owned(Actor a, String id) {
		var asset = meta.require(a.tenant(), "dialog", id, Turn.class);
		if (!visible(a, asset, allowed(a))) throw SalesScope.denied();
		return asset;
	}

	Asset<Turn> feedback(Actor a, Feedback f) {
		a.require("run:rate");
		if (!Set.of("正确", "指标错误", "条件错误", "结果有误", "其他").contains(String.valueOf(f.rating()))) throw SalesPlan.invalid();
		var t = owned(a, f.id()).body();
		return meta.save(a, "dialog", f.id(), f.revision(),
			new Turn(t.dataset(), t.version(), t.parent(), t.title(), t.intent(), t.query(), t.batch(), t.created(), f.rating()));
	}

	// 从分析页转入时只接受问数协议能完整表达的条件，所有字段和范围再次按登录身份解析。
	private Turn fromStudy(Actor actor, Ask req, List<Release> metrics, List<Field> groups, String date) {
		actor.require("study:run");
		actor.require("study:read");
		var q = req.context().query();
		if (q == null || req.parent() != null) throw SalesPlan.invalid();
		explorer.validate(actor, q);
		if (q.groups().size() > 1 || q.time() != null && !q.time().equals(date) || !Set.of("region", "channel").containsAll(q.filters().keySet()))
			throw SalesPlan.invalid();
		String metric = metrics.stream().filter(m -> m.key().equals(q.metric())).map(m -> m.spec().name()).findFirst().orElseThrow(SalesScope::denied);
		String group = q.groups().isEmpty() ? null
			: groups.stream().filter(g -> g.key().equals(q.groups().get(0))).map(Field::name).findFirst().orElseThrow(SalesScope::denied);
		Period period = q.start() == null ? Period.ALL : Period.KEEP;
		var intent = new Intent(metric, group, q.filters().get("region"), q.filters().get("channel"), period, q.compare() == null ? Compare.NONE : q.compare());
		return new Turn(req.dataset(), req.version(), null, metric, intent, q, req.context().batch(), Instant.now(), null);
	}

	Reply ask(Actor a, Ask req, Runnable confirm) {
		allowed(a);
		if (req.question() == null || req.question().isBlank() || req.question().length() > 180) throw SalesPlan.invalid();
		var definition = datasets.published(a, req.dataset(), req.version());
		var library = semantics.library(a);
		var metrics = new ArrayList<>(library.current().stream().filter(r -> r.spec().dataset().equals(req.dataset())
			&& r.spec().version()==req.version()).toList());
		Turn parent = req.parent()==null ? null : owned(a, req.parent()).body();
		if (req.context()!=null && (parent!=null || req.context().query()==null)) throw SalesPlan.invalid();
		String pinned = parent!=null ? parent.query().metric() : req.context()!=null ? req.context().query().metric() : null;
		if (pinned!=null) {
			var original=library.executable().filter(r -> r.key().equals(pinned)).findFirst().orElseThrow(SalesScope::denied);
			if (!original.spec().dataset().equals(req.dataset()) || original.spec().version()!=req.version()) throw Metadata.conflict();
			// 旧分析和会话按当时的版本追问，避免同名新口径替代已审核的历史公式。
			var words = new java.util.HashSet<>(original.spec().aliases());
			words.add(original.spec().name());
			metrics.removeIf(r -> r.code().equals(original.code()) || words.contains(r.spec().name())
				|| r.spec().aliases().stream().anyMatch(words::contains));
			metrics.add(0,original);
		}
		if (metrics.isEmpty()) throw SalesScope.denied();
		var fields = definition.fields();
		var groups = fields.stream().filter(f -> f.role() == Role.DIMENSION || f.role() == Role.TIME).toList();
		var date = fields.stream().filter(f -> f.role() == Role.TIME).map(Field::key).findFirst().orElse(null);
		var names = fields.stream().map(Field::key).toList();
		var options = new Options(metrics.stream().map(r -> new Word(r.spec().name(), r.spec().aliases(), r.spec().meaning())).toList(),
			groups.stream().map(Field::name).toList(), names.contains("region") ? a.scope().visibleRegions() : List.of(),
			names.contains("channel") ? a.scope().visibleChannels() : List.of(), date != null);
		Turn previous = req.context() != null ? fromStudy(a, req, metrics, groups, date) : parent;
		if (previous != null && (!previous.dataset().equals(req.dataset()) || previous.version() != req.version())) throw Metadata.conflict();
		var suggestions = new ArrayList<String>();
		if (!groups.isEmpty()) {
			String g = groups.stream().filter(f -> f.key().equals("region")).findFirst().orElse(groups.get(0)).name();
			for (Release r : metrics.stream().limit(3).toList())
				suggestions.add((date == null ? "" : "上周") + r.spec().name() + "按" + g + "拆分");
		}
		var scope = questions.inspect(req.question(),options.regions(),options.channels());
		if (scope.ambiguous()) return new Reply(null, "每次可指定一个区域和一个渠道。请改为单选，或按区域、渠道分组查看。", null, null, suggestions, null);
		var match = vocabulary.lookup(a, req.question().strip(), metrics);
		if (match.ambiguous()) return new Reply(null, "匹配到多个指标，请改用完整指标名称。", null, null, suggestions, null);
		var plan = model.plan(a.scope(), match.text(), previous == null ? null : previous.intent(), options);
		if (plan == null) return new Reply(null, "请明确指标和时间范围，或选择下方示例。", null, null, suggestions, null);
		if (plan.region() != null && !options.regions().contains(plan.region()) || plan.channel() != null && !options.channels().contains(plan.channel()))
			throw SalesScope.denied();
		if (!scope.accepts(previous==null ? null : previous.intent().region(), previous==null ? null : previous.intent().channel(),
				plan.region(),plan.channel()))
			return new Reply(null, "识别的范围与问题或上次筛选不一致。请写明区域、渠道，或明确要求全部区域、全部渠道。", null, null, suggestions, null);
		var metric = metrics.stream().filter(r -> r.spec().name().equals(plan.metric())).findFirst().orElseThrow(SalesScope::denied);
		if (match.citation() != null && !metric.key().equals(match.citation().metric()))
			return new Reply(null, "模型理解与已复核知识冲突，请明确指标。", null, null, suggestions, null);
		Field group = plan.group() == null ? null : groups.stream().filter(f -> f.name().equals(plan.group())).findFirst().orElseThrow(SalesScope::denied);
		LocalDate end = datasets.weekEnd();
		LocalDate start;
		switch (plan.period()) {
			case WEEK -> start = end.minusWeeks(1);
			case MONTH -> {
				end = datasets.today().withDayOfMonth(1);
				start = end.minusMonths(1);
			}
			case ALL -> {
				start = null;
				end = null;
			}
			case KEEP -> {
				if (previous == null) throw SalesPlan.invalid();
				start = previous.query().start();
				end = previous.query().end();
			}
			default -> throw SalesPlan.invalid();
		}
		if (date == null && start != null || start == null && plan.compare() != Compare.NONE) throw SalesPlan.invalid();
		var filters = new HashMap<String, String>();
		if (plan.region() != null) filters.put("region", plan.region());
		if (plan.channel() != null) filters.put("channel", plan.channel());
		Query query = new Query(metric.key(), group == null ? List.of() : List.of(group.key()), filters, start == null ? null : date, start, end,
			plan.compare());
		confirm.run();
		var result = explorer.run(a, query);
		confirm.run();
		if (previous != null && !Objects.equals(result.batch(), previous.batch())) throw Metadata.conflict();
		var intent = plan.period() == Period.KEEP
			? new Intent(plan.metric(), plan.group(), plan.region(), plan.channel(), previous.intent().period(), plan.compare())
			: plan;
		// 历史只保留结构化口径，避免把用户原文、模型原文或业务结果写入元数据库。
		var title = metric.spec().name() + (plan.group() == null ? " · 合计" : " · 按" + plan.group())
			+ (filters.isEmpty() ? "" : " · " + String.join(" / ", filters.values()));
		if (match.citation() != null && !match.equals(vocabulary.lookup(a, req.question().strip(), metrics))) throw Metadata.conflict();
		var saved = meta.save(a, "dialog", null, 0,
			new Turn(req.dataset(), req.version(), req.parent(), title, intent, query, result.batch(), Instant.now(), null));
		if (!options.regions().isEmpty()) suggestions.add(0, "只看" + options.regions().get(0));
		if (!options.channels().isEmpty()) suggestions.add(0, "只看" + options.channels().get(0));
		String chart = group == null ? "NUMBER" : group.role() == Role.TIME ? "LINE" : result.rows().size() > 15 ? "TABLE" : "BAR";
		return new Reply(saved, null, result, chart, suggestions, match.citation());
	}
}
