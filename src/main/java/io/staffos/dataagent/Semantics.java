package io.staffos.dataagent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;

@Service
class Semantics {
	enum Op {
		SUM, COUNT, AVG, MIN, MAX, DISTINCT, ADD, SUBTRACT, MULTIPLY, DIVIDE, PERCENT;

		boolean composite() {
			return this == ADD || this == SUBTRACT || this == MULTIPLY || this == DIVIDE || this == PERCENT;
		}
	}

	record Spec(String name, List<String> aliases, String meaning, String unit, String dataset, int version,
		Op op, String field, String filter, String equalsValue, String left, String right) {
	}

	record Release(String code, int version, Spec spec, long author, long reviewer, String evidence) {
		String key() {
			return code + "@" + version;
		}
	}

	record Metric(Spec draft, long author, boolean pending, Release active, String note) {
	}

	record Edit(String id, int revision, String action, Spec spec, Integer restore) {
	}

	record Review(String id, int revision, Boolean approve, String evidence, String action, Boolean acknowledgeRatio) {
		Review(String id, int revision, boolean approve, String evidence) {
			this(id, revision, approve, evidence, null, null);
		}
	}

	record Library(List<Release> current, List<Asset<Metric>> drafts, List<Release> history,
		boolean edit, boolean review, boolean explore, java.time.LocalDate end, boolean trial) {
	}

	private final Metadata meta;
	private final Datasets datasets;

	Semantics(Metadata meta, Datasets datasets) {
		this.meta = meta;
		this.datasets = datasets;
	}

	private static Release seed(String code, String name, String alias, String meaning, String unit, Op op, String arg, String other) {
		boolean combined = op.composite();
		return new Release(code, code.equals("NET") ? 2 : 1,
			new Spec(name, List.of(alias), meaning, unit, "sales", 1, op, combined ? null : arg, combined ? null : "kind",
				combined ? null : other, combined ? arg : null, combined ? other : null), 0, 0, "内置销售口径");
	}

	static final List<Release> SALES = List.of(
		seed("PAID", "实收金额", "收款金额", "成功入账的收款合计", "分", Op.SUM, "amount_cents", "PAY"),
		seed("REFUND", "退款金额", "退回金额", "成功入账的退款合计", "分", Op.SUM, "amount_cents", "REFUND"),
		seed("NET", "净销售额", "净额", "实收减去同期入账退款", "分", Op.SUBTRACT, "PAID@1", "REFUND@1"),
		seed("PAY_COUNT", "收款笔数", "支付次数", "成功收款流水条数", "笔", Op.COUNT, "amount_cents", "PAY"),
		seed("RETURN_COUNT", "退款笔数", "退款次数", "成功退款流水条数", "笔", Op.COUNT, "amount_cents", "REFUND"),
		seed("PAY_AVG", "笔均收款", "平均收款", "实收金额除以收款笔数", "分/笔", Op.DIVIDE, "PAID@1", "PAY_COUNT@1"),
		seed("RETURN_AVG", "笔均退款", "平均退款", "退款金额除以退款笔数", "分/笔", Op.DIVIDE, "REFUND@1", "RETURN_COUNT@1"),
		seed("RETURN_RATE", "退款金额占比", "退款率", "同期退款金额除以实收金额，按百分比表示", "%", Op.PERCENT, "REFUND@1", "PAID@1"),
		seed("PAY_MAX", "最大单笔收款", "最高收款", "成功收款中的最大单笔金额", "分", Op.MAX, "amount_cents", "PAY"),
		seed("PAY_MIN", "最小单笔收款", "最低收款", "成功收款中的最小单笔金额", "分", Op.MIN, "amount_cents", "PAY"));

	private boolean eligible(Actor actor, String code) {
		return actor.steward() && actor.has("metric:" + code) && actor.has("data:manage");
	}

	Library library(Actor actor) {
		actor.require("data:read");
		actor.require("metric:read");
		var visible = datasets.authorized(actor);
		var releases = new ArrayList<Release>();
		if (visible.containsKey("sales@1")) releases.addAll(SALES);
		boolean edit = eligible(actor, "edit");
		boolean review = eligible(actor, "publish");
		var drafts = new ArrayList<Asset<Metric>>();
		for (var a : meta.list(actor.tenant(), "metric", Metric.class)) {
			var r = a.body().active();
			if (r != null && visible.containsKey(ref(r.spec())) && fieldsAllowed(actor, r, visible.get(ref(r.spec())))) releases.add(r);
			if (edit || review) drafts.add(a);
		}
		var history = edit || review ? meta.list(actor.tenant(), "release", Release.class).stream().map(Asset::body).toList() : List.<Release>of();
		return new Library(releases, drafts, history, edit, review, actor.has("explore:run") && actor.scope().canQuery(), datasets.weekEnd(),
			(edit || review) && actor.has("metric:trial") && actor.has("explore:run") && actor.scope().canQuery());
	}

	private static String ref(Spec spec) {
		return spec.dataset() + "@" + spec.version();
	}

	Release active(Actor actor, String key) {
		return library(actor).current().stream().filter(r -> r.key().equals(key)).findFirst().orElseThrow(SalesScope::denied);
	}

	// 引用锁定到发布时的版本，不随被引用指标的新版本漂移。
	private Release resolve(long tenant, String key) {
		if (key == null || key.length() > 75) throw SalesPlan.invalid();
		return SALES.stream().filter(r -> r.key().equals(key)).findFirst()
			.orElseGet(() -> meta.require(tenant, "release", key, Release.class).body());
	}

	Map<String, Release> dependencies(Actor actor, Release root) {
		Map<String, Release> resolved = new LinkedHashMap<>();
		collect(actor.tenant(), root, new HashSet<>(), resolved);
		return resolved;
	}

	private boolean fieldsAllowed(Actor actor, Release root, Definition definition) {
		var keys = definition.fields().stream().map(Field::key).collect(java.util.stream.Collectors.toSet());
		return dependencies(actor, root).values().stream().map(Release::spec)
			.allMatch(s -> (s.field() == null || keys.contains(s.field())) && (s.filter() == null || keys.contains(s.filter())));
	}

	private void collect(long tenant, Release r, Set<String> path, Map<String, Release> resolved) {
		if (!path.add(r.code()) || path.size() > 8) throw SalesPlan.invalid();
		var s = r.spec();
		if (s.op().composite()) {
			var a = resolve(tenant, s.left());
			var b = resolve(tenant, s.right());
			if (!ref(a.spec()).equals(ref(s)) || !ref(b.spec()).equals(ref(s))) throw SalesPlan.invalid();
			if ((s.op() == Op.ADD || s.op() == Op.SUBTRACT) && (!a.spec().unit().equals(b.spec().unit()) || !s.unit().equals(a.spec().unit())))
				throw SalesPlan.invalid();
			if (s.op() == Op.PERCENT && (!s.unit().equals("%") || !a.spec().unit().equals(b.spec().unit()))) throw SalesPlan.invalid();
			collect(tenant, a, path, resolved);
			collect(tenant, b, path, resolved);
		}
		resolved.put(r.key(), r);
		// 深度优先回溯时父节点也占额度，重复引用的同一版本只计一次。
		if (resolved.size() > 32) throw SalesPlan.invalid();
		path.remove(r.code());
	}

	private MetricRules.Assessment assess(Actor actor, String id, Spec s) {
		if (s == null || s.op() == null || !Datasets.label(s.name()) || !Datasets.label(s.unit()) || s.meaning() == null
			|| s.meaning().isBlank() || s.meaning().length() > 500 || s.aliases() == null || s.aliases().size() > 12) throw SalesPlan.invalid();
		Definition d = datasets.published(actor, s.dataset(), s.version());
		var words = new HashSet<String>();
		words.add(s.name());
		for (String alias : s.aliases()) if (!Datasets.label(alias) || !words.add(alias)) throw SalesPlan.invalid();
		var conflicts = new ArrayList<String>();
		var current = library(actor).current();
		for (var other : current) {
			if (other.code().equals(id) || !ref(other.spec()).equals(ref(s))) continue;
			if (words.contains(other.spec().name()) || other.spec().aliases().stream().anyMatch(words::contains))
				conflicts.add("名称或同义词与「" + other.spec().name() + "」重复");
		}
		// 词条和指标共用同一模型内的名称。反向检查避免后发布的指标抢占已审核的业务词。
		for (var asset : meta.list(actor.tenant(), "guide", Guides.Guide.class)) {
			var g = asset.body();
			if (g.status() == Guides.Status.PUBLISHED && g.article() != null && ref(s).equals(g.model())
				&& g.article().terms().stream().anyMatch(words::contains)) conflicts.add("名称或同义词已被发布的业务词条使用");
		}
		if (s.op().composite()) {
			if (s.field() != null || s.filter() != null || s.equalsValue() != null) throw SalesPlan.invalid();
		} else {
			if (s.left() != null || s.right() != null) throw SalesPlan.invalid();
			var field = d.fields().stream().filter(f -> f.key().equals(s.field())).findFirst().orElseThrow(SalesPlan::invalid);
			if (field.role() != Role.MEASURE && s.op() != Op.COUNT && s.op() != Op.DISTINCT) throw SalesPlan.invalid();
			if ((s.filter() == null) != (s.equalsValue() == null)) throw SalesPlan.invalid();
			if (s.filter() != null && (!Datasets.label(s.equalsValue()) || d.fields().stream()
				.noneMatch(f -> f.role() == Role.DIMENSION && f.key().equals(s.filter())))) throw SalesPlan.invalid();
		}
		var root = new Release(id, 0, s, actor.uid(), 0, "");
		var tree = dependencies(actor, root);
		return MetricRules.assess(d,root,tree,current,conflicts);
	}

	MetricRules.Assessment inspect(Actor actor, Edit command) {
		if (!eligible(actor,"edit")) throw SalesScope.denied();
		if (command.restore()!=null) throw SalesPlan.invalid();
		if (command.id()==null) {
			if (command.revision()!=0) throw SalesPlan.invalid();
			return assess(actor, "draft", command.spec());
		}
		var a = meta.require(actor.tenant(), "metric", command.id(), Metric.class);
		if (a.revision()!=command.revision() || a.body().pending()) throw Metadata.conflict();
		return assess(actor,a.id(),command.spec());
	}

	MetricRules.Assessment inspect(Actor actor, Review command) {
		if (!eligible(actor,"publish")) throw SalesScope.denied();
		if (command.approve()!=null || command.evidence()!=null || command.acknowledgeRatio()!=null || command.id()==null)
			throw SalesPlan.invalid();
		var a = meta.require(actor.tenant(), "metric", command.id(), Metric.class);
		if (a.revision()!=command.revision() || !a.body().pending()) throw Metadata.conflict();
		return assess(actor,a.id(),a.body().draft());
	}

	Metric trialDraft(Actor actor, String id, int revision) {
		actor.require("metric:read");
		actor.require("metric:trial");
		actor.require("data:read");
		actor.require("explore:run");
		if (!actor.scope().canQuery() || !eligible(actor, "edit") && !eligible(actor, "publish")) throw SalesScope.denied();
		var asset = meta.require(actor.tenant(), "metric", id, Metric.class);
		if (revision != asset.revision()) throw Metadata.conflict();
		assess(actor, id, asset.body().draft()).validateNames();
		return asset.body();
	}

	Asset<Metric> edit(Actor actor, Edit edit) {
		if (!eligible(actor, "edit")) throw SalesScope.denied();
		meta.lockCatalog(actor.tenant());
		String id = edit.id() == null ? UUID.randomUUID().toString() : edit.id();
		var old = edit.id() == null ? null : meta.require(actor.tenant(), "metric", id, Metric.class).body();
		if (old != null && old.pending()) throw Metadata.conflict();
		if (!List.of("save", "submit", "restore").contains(String.valueOf(edit.action()))) throw SalesPlan.invalid();
		Spec spec = edit.spec();
		if ("restore".equals(edit.action())) {
			spec = meta.require(actor.tenant(), "release", id + "@" + edit.restore(), Release.class).body().spec();
		}
		assess(actor, id, spec).validateNames();
		return meta.save(actor, "metric", id, edit.revision(), new Metric(spec, actor.uid(), !"save".equals(edit.action()),
			old == null ? null : old.active(), ""));
	}

	Asset<Metric> review(Actor actor, Review review) {
		if (!eligible(actor, "publish")) throw SalesScope.denied();
		if (review.approve()==null || review.action()!=null || review.id()==null) throw SalesPlan.invalid();
		meta.lockCatalog(actor.tenant());
		var m = meta.require(actor.tenant(), "metric", review.id(), Metric.class).body();
		if (!m.pending()) throw Metadata.conflict();
		if (m.author() == actor.uid()) throw SalesScope.denied();
		if (review.evidence() == null || review.evidence().isBlank() || review.evidence().length() > 300) throw SalesPlan.invalid();
		var active = m.active();
		var evidence = review.evidence().strip();
		if (review.approve()) {
			var report = assess(actor, review.id(), m.draft());
			report.approve(Boolean.TRUE.equals(review.acknowledgeRatio()));
			if (report.policy().rowRatio()) evidence = "已核实逐行比值 · " + evidence;
			active = new Release(review.id(), active == null ? 1 : active.version() + 1, m.draft(), m.author(), actor.uid(), evidence);
			meta.save(actor, "release", active.key(), 0, active);
		}
		return meta.save(actor, "metric", review.id(), review.revision(), new Metric(m.draft(), m.author(), false, active, evidence));
	}
}
