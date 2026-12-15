package io.staffos.dataagent;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Datasets.CheckState;
import io.staffos.dataagent.Datasets.ConnectionCheck;
import io.staffos.dataagent.Datasets.Dataset;
import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Datasets.Source;
import io.staffos.dataagent.Datasets.ViewCheck;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Binding;
import io.staffos.dataagent.Warehouse.Field;
import tools.jackson.databind.ObjectMapper;

/** 批量接入只解析部署清单中的连接键。预检不持有元数据事务，写入时按租户串行核对。 */
@Service
class SourceIntake {
	record Entry(String binding, String name, List<String> drafts, String existing, int revision) {}
	record Batch(List<Entry> entries, String proof) {}
	record View(String name, String state, List<Field> fields, boolean draft) {}
	record Result(String binding, String name, List<View> views) {}
	record Preview(List<Result> results, String proof) {}
	record Saved(int connections, int drafts) {}
	private record Probe(Binding binding, Entry entry, Result result, List<ViewCheck> checks) {}

	private final Metadata meta;
	private final Warehouse warehouse;
	private final ObjectMapper mapper;
	private final Clock clock;
	private final byte[] salt = new byte[32];

	SourceIntake(Metadata meta, Warehouse warehouse, ObjectMapper mapper, Clock clock) {
		this.meta = meta;
		this.warehouse = warehouse;
		this.mapper = mapper;
		this.clock = clock;
		new java.security.SecureRandom().nextBytes(salt);
	}

	Object handle(Actor actor, Batch batch, boolean commit, Runnable confirm) {
		actor.manage("data:manage");
		if (batch == null || batch.entries() == null || batch.entries().isEmpty() || batch.entries().size() > 8
			|| commit && batch.proof() == null) throw SalesPlan.invalid();
		var selected = select(actor, batch.entries());
		var checks = new ArrayList<Probe>();
		long deadline = System.nanoTime() + 25_000_000_000L;
		for (var entry : batch.entries()) checks.add(probe(actor, selected.get(entry.binding()).binding(), entry, deadline));
		var results = checks.stream().map(Probe::result).toList();
		boolean ready = results.stream().flatMap(r -> r.views().stream()).allMatch(v -> "READY".equals(v.state()));
		var proof = ready ? proof(actor, batch.entries(), selected, results) : null;
		if (!commit) {
			confirm.run();
			return new Preview(results, proof);
		}
		if (!batch.proof().equals(proof)) throw Metadata.conflict();
		return meta.atomic(() -> {
			meta.lockCatalog(actor.tenant());
			if (!selected.equals(select(actor, batch.entries()))) throw Metadata.conflict();
			int added = 0, drafts = 0;
			for (var checked : checks) {
				var entry = checked.entry();
				String id = entry.existing();
				if (id == null) {
					id = saveSource(actor, checked);
					added++;
				}
				for (var view : checked.result().views()) {
					if (!view.draft()) continue;
					var name = entry.name() + " · " + view.name();
					var definition = new Definition(name.length() <= 64 ? name : view.name(), id, view.name(), view.fields(), null);
					Datasets.checkDefinition(definition);
					meta.save(actor, "dataset", null, 0, new Dataset(definition, null, 0, null, false));
					drafts++;
				}
			}
			confirm.run();
			return new Saved(added, drafts);
		});
	}

	private Map<String,Warehouse.ConnectionSpec> select(Actor actor, List<Entry> entries) {
		var bindings = warehouse.registry(actor.tenant()).stream().collect(Collectors.toMap(Warehouse.ConnectionSpec::key, Function.identity()));
		var current = meta.list(actor.tenant(), "source", Source.class);
		var names = new HashSet<String>();
		var selected = new LinkedHashMap<String,Warehouse.ConnectionSpec>();
		int total = 0;
		for (var item : entries) {
			if (item == null || !Datasets.label(item.name()) || item.drafts() == null || item.binding() == null
				|| !names.add(item.name()) || selected.containsKey(item.binding())) throw SalesPlan.invalid();
			var binding = bindings.get(item.binding());
			if (item.drafts().stream().anyMatch(v -> !Warehouse.identifier(v))) throw SalesPlan.invalid();
			if (binding == null || !binding.views().containsAll(item.drafts())) throw SalesScope.denied();
			total += binding.views().size();
			if (total > 40 || binding.views().stream().distinct().count() != binding.views().size()
				|| item.drafts().stream().distinct().count() != item.drafts().size()) throw SalesPlan.invalid();
			if (item.existing() == null) {
				if (item.revision() != 0 || current.stream().anyMatch(a -> a.body().binding().equals(item.binding())
						|| a.body().name().equals(item.name()))) throw Metadata.conflict();
			} else {
				if (item.drafts().isEmpty()) throw SalesPlan.invalid();
				var existing = current.stream().filter(a -> item.existing().equals(a.id())).findFirst().orElseThrow(SalesScope::denied);
				if (existing.revision() != item.revision() || existing.body().disabled() || !existing.body().binding().equals(item.binding())
					|| !existing.body().name().equals(item.name())) throw Metadata.conflict();
				if (meta.list(actor.tenant(), "dataset", Dataset.class).stream().map(Asset::body).anyMatch(d ->
					uses(d.draft(), item) || uses(d.published(), item))) throw Metadata.conflict();
			}
			selected.put(binding.key(), binding);
		}
		return selected;
	}

	private boolean uses(Definition d, Entry item) {
		return d != null && d.source().equals(item.existing()) && item.drafts().contains(d.view());
	}

	private Probe probe(Actor actor, Binding binding, Entry entry, long deadline) {
		var views = new ArrayList<View>();
		var checks = new ArrayList<ViewCheck>();
		boolean offline = false;
		for (var name : binding.views()) {
			long start = System.nanoTime();
			var state = CheckState.READY;
			boolean draft = entry.drafts().contains(name);
			List<Field> fields = List.of();
			try {
				if (start > deadline) throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT);
				if (offline) throw new Warehouse.ConnectionUnavailable();
				fields = warehouse.use(actor.tenant(), binding.key(), name, Warehouse.Table::fields);
				if (draft) Datasets.checkDefinition(new Definition(entry.name(), binding.key(), name, fields, null));
			} catch (Warehouse.ConnectionUnavailable e) {
				offline = true;
				state = CheckState.DATABASE_UNAVAILABLE;
			} catch (ResponseStatusException e) {
				if (e.getStatusCode().value() == 504) throw e;
				state = e.getStatusCode().value() == 400 ? CheckState.INVALID_SCHEMA : CheckState.VIEW_UNAVAILABLE;
			}
			views.add(new View(name, state.name(), fields, draft));
			checks.add(new ViewCheck(name, state, fields.size(), (System.nanoTime() - start) / 1_000_000));
		}
		return new Probe(binding, entry, new Result(binding.key(), entry.name(), views), checks);
	}

	private String proof(Actor actor, List<Entry> entries, Map<String,Warehouse.ConnectionSpec> selected, List<Result> results) {
		try {
			var digest = MessageDigest.getInstance("SHA-256");
			digest.update(salt);
			return HexFormat.of().formatHex(digest.digest(mapper.writeValueAsBytes(
				List.of(actor.tenant(), actor.uid(), entries, selected, results))));
		} catch (NoSuchAlgorithmException impossible) {
			throw new IllegalStateException(impossible);
		}
	}

	private String saveSource(Actor actor, Probe checked) {
		var key = checked.binding().key();
		var src = meta.save(actor, "source", null, 0, new Source(checked.entry().name(), key, null, false));
		var columns = new TreeMap<String,String>();
		for (var v : checked.result().views()) for (var f : v.fields()) columns.put(v.name() + "." + f.key(), f.type());
		var at = clock.instant();
		meta.save(actor, "source-check", src.id(), 0, new ConnectionCheck(key, src.revision(), CheckState.READY, at, checked.checks()));
		meta.save(actor, SourceWatch.KIND, src.id(), 0,
			new SourceWatch.Watch(src.revision(), 0, null, columns, columns, at, List.of(), 0));
		return src.id();
	}
}
