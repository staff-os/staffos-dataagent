package io.staffos.dataagent;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Semaphore;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Datasets.Command;
import io.staffos.dataagent.Datasets.Dataset;
import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.ModelRevisions.Observed;
import io.staffos.dataagent.SourceMapping.Outline;
import io.staffos.dataagent.SourceMapping.Part;
import io.staffos.dataagent.StaffAccess.Actor;
import tools.jackson.databind.ObjectMapper;

/** 迁移从当前发布版派生新草稿。试算和提交均直读，长查询不占用元数据写锁。 */
@Service
class SourceMigration {
	record Request(Part target, Map<String,String> mapping, String proof, String schema) {}
	record Inspection(Outline outline, String schema) {}
	record Trial(Observed before, Observed after, Map<String,String> renamed, Datasets.Impact impact, String proof) {}
	private final PreviewTickets tickets;
	private final Datasets datasets;
	private final Metadata meta;
	private final ModelRevisions revisions;
	private final ObjectMapper mapper;
	private final Semaphore slots = new Semaphore(2);

	SourceMigration(Metadata meta, Datasets datasets, ModelRevisions revisions, ObjectMapper mapper, Clock clock) {
		this.meta = meta;
		this.datasets = datasets;
		this.revisions = revisions;
		this.mapper = mapper;
		this.tickets = new PreviewTickets(clock);
	}

	static boolean handles(String action) {
		return "inspectMigration".equals(action) || "trialMigration".equals(action) || "applyMigration".equals(action);
	}

	Object handle(Actor actor, Command cmd, Runnable confirm) {
		actor.manage("data:manage");
		actor.require("data:profile");
		actor.require("data:preview");
		var r = cmd.migration();
		if (!handles(cmd.action()) || r == null || cmd.id() == null || "sales".equals(cmd.id()) || cmd.revision() < 1
			|| cmd.version() == null || cmd.version() < 1 || cmd.dataset() != null || cmd.source() != null || cmd.view() != null
			|| cmd.batch() != null || cmd.direct() != null || cmd.rollback() != null || cmd.minutes() != null
			|| r.target() == null || r.target().kind() == null || !Datasets.label(r.target().source())
			|| !Warehouse.identifier(r.target().view()) || r.mapping() != null && r.mapping().size() > 80)
			throw SalesPlan.invalid();
		boolean inspect = "inspectMigration".equals(cmd.action());
		boolean apply = "applyMigration".equals(cmd.action());
		if (inspect != (r.mapping() == null) || inspect != (r.schema() == null) || apply != (r.proof() != null)
			|| apply && r.proof().length() != 36) throw SalesPlan.invalid();
		if (!slots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
		try {
			return run(actor, cmd, confirm, inspect, apply);
		} finally {
			slots.release();
		}
	}

	private Asset<Dataset> editable(long tenant, Command cmd) {
		var item = meta.require(tenant, "dataset", cmd.id(), Dataset.class);
		var body = item.body();
		if (item.revision() != cmd.revision() || body.published() == null || body.version() != cmd.version()
			|| body.submittedBy() != null || body.retired() || body.rollback() != null
			|| body.draft() != null && !body.draft().equals(body.published())) throw Metadata.conflict();
		return item;
	}

	private Map<String,Integer> pins(long tenant, Definition d, Part target) {
		var versions = datasets.revisions(tenant, d);
		var source = datasets.source(tenant, target.source());
		if (versions == null || source.disabled() || "ledger".equals(source.binding())) throw SalesScope.denied();
		var all = new TreeMap<>(versions);
		all.put(target.source(), meta.require(tenant, "source", target.source(), Datasets.Source.class).revision());
		return all;
	}

	private Object run(Actor actor, Command cmd, Runnable confirm, boolean inspect, boolean apply) {
		long tenant = actor.tenant();
		var asset = editable(tenant, cmd);
		var d = asset.body().published();
		var r = cmd.migration();
		var target = r.target();
		var part = SourceMapping.parts(d).stream().filter(p -> p.kind() == target.kind() && p.position() == target.position())
			.findFirst().orElseThrow(SalesPlan::invalid);
		if (part.equals(target)) throw SalesPlan.invalid();
		var pins = pins(tenant, d, target);
		var old = datasets.source(tenant, part.source());
		var next = datasets.source(tenant, target.source());
		var before = datasets.fields(tenant, old.binding(), part.view());
		var after = datasets.fields(tenant, next.binding(), target.view());
		if (after.size() > 512) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
		var outline = SourceMapping.outline(d, part, target, before, after,
			FileSources.isBinding(old.binding()) || FileSources.isBinding(next.binding()));
		String schema = fingerprint(actor.scope(), asset.id(), asset.revision(), pins, outline);
		if (inspect) {
			check(actor, cmd, asset, pins);
			confirm.run();
			return new Inspection(outline, schema);
		}
		if (!schema.equals(r.schema())) throw Metadata.conflict();
		var mapped = new SourceMapping(d, outline, after, r.mapping());
		var candidate = mapped.build();
		datasets.validate(actor, d, false);
		datasets.validate(actor, candidate, false);
		var impact = datasets.dependencies(tenant, asset.id(), asset.body().version());
		var a = revisions.observe(actor, d);
		var b = revisions.observe(actor, candidate);
		String report = fingerprint(schema, new TreeMap<>(r.mapping()), impact,
			a.rows(), a.sums(), a.missing(), b.rows(), b.sums(), b.missing());
		if (!apply) {
			check(actor, cmd, asset, pins);
			confirm.run();
			return new Trial(a, b, mapped.renamed(), impact, tickets.issue(actor, report));
		}
		return meta.atomic(() -> {
			meta.lockCatalog(tenant);
			check(actor, cmd, asset, pins);
			if (!impact.equals(datasets.dependencies(tenant, asset.id(), asset.body().version()))) throw Metadata.conflict();
			confirm.run();
			tickets.consume(actor, r.proof(), report);
			return meta.save(actor, "dataset", asset.id(), asset.revision(),
				new Dataset(candidate, d, asset.body().version(), null, false));
		});
	}

	private void check(Actor actor, Command cmd, Asset<Dataset> asset, Map<String,Integer> pins) {
		if (!asset.equals(editable(actor.tenant(), cmd))
			|| !pins.equals(pins(actor.tenant(), asset.body().published(), cmd.migration().target()))) throw Metadata.conflict();
	}

	record Column(String key, String header, List<String> uses) {}
	record Input(String kind, int position, String sourceId, String sourceName, String view, List<Column> columns) {}
	record Comparison(List<Input> before, List<Input> after) {}

	// 发布人员只需要核对草稿及原版本引用到的业务列，不能据此获取连接配置或文件其他列。
	Comparison review(Actor actor, Datasets.Review cmd) {
		actor.manage("data:publish");
		if (cmd.id() == null || cmd.version() != null) throw SalesPlan.invalid();
		var asset = meta.require(actor.tenant(), "dataset", cmd.id(), Dataset.class);
		var body = asset.body();
		if (asset.revision() != cmd.revision() || body.submittedBy() == null || body.draft() == null)
			throw Metadata.conflict();
		var sources = new java.util.HashMap<String,Datasets.Source>();
		datasets.sources(actor.tenant()).forEach(s -> sources.put(s.id(),s.body()));
		var result = new Comparison(inputs(actor, body.published(), sources), inputs(actor, body.draft(), sources));
		if (!asset.equals(meta.require(actor.tenant(), "dataset", cmd.id(), Dataset.class))) throw Metadata.conflict();
		return result;
	}

	private List<Input> inputs(Actor actor, Definition d, Map<String,Datasets.Source> sources) {
		if (d == null) return List.of();
		return SourceMapping.parts(d).stream().map(part -> {
			var source = sources.get(part.source());
			if (source == null) throw Metadata.conflict();
			var titles = new java.util.HashMap<String,String>();
			if (FileSources.isBinding(source.binding())) {
				var file = meta.require(actor.tenant(), "file-source", source.binding(), FileSources.Snapshot.class);
				file.body().columns().forEach(c -> titles.put(c.key(), c.label()));
			}
			var selected = SourceMapping.uses(d, part).entrySet().stream()
				.filter(e -> !Preparation.SCOPE.contains(e.getKey()))
				.map(e -> new Column(e.getKey(), titles.get(e.getKey()), List.copyOf(e.getValue()))).toList();
			return new Input(part.kind().name(), part.position(), part.source(), source.name(), part.view(), selected);
		}).toList();
	}

	private String fingerprint(Object... values) {
		return PreviewTickets.sha(mapper.writeValueAsBytes(List.of(values)));
	}
}
