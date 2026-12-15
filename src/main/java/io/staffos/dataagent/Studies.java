
package io.staffos.dataagent;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import io.staffos.dataagent.Explorer.Query;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;

@Service
class Studies {
	record Step(Query query, String chart, Integer parent, String batch) {
	}

	record Notebook(String title, List<Step> steps, Instant changed) {
	}

	record Edit(String id, int revision, String title, List<Step> steps, boolean remove) {
	}

	record Shelf(List<Asset<Notebook>> items, boolean edit) {
	}

	private final Metadata meta;
	private final Semantics semantics;
	private final Explorer explorer;

	Studies(Metadata meta, Semantics semantics, Explorer explorer) {
		this.meta = meta;
		this.semantics = semantics;
		this.explorer = explorer;
	}

	private Set<String> visible(Actor actor) {
		actor.require("study:read");
		actor.require("study:run");
		var library = semantics.library(actor);
		if (!library.explore()) throw SalesScope.denied();
		return library.current().stream().map(Semantics.Release::key).collect(Collectors.toSet());
	}

	private boolean allowed(Actor actor, Set<String> keys, Asset<Notebook> asset, java.util.function.Predicate<Query> valid) {
		return actor.uid() == asset.owner() && asset.body().steps().stream().allMatch(s -> keys.contains(s.query().metric()) && valid.test(s.query()));
	}

	Shelf list(Actor actor) {
		var keys = visible(actor);
		var valid = explorer.visibleQueries(actor);
		return new Shelf(meta.personal(actor, "study", Notebook.class).stream().filter(asset -> allowed(actor, keys, asset, valid)).toList(),
			actor.has("study:edit"));
	}

	Asset<Notebook> save(Actor actor, Edit edit) {
		actor.require("study:edit");
		var keys = visible(actor);
		if (edit.id() != null) {
			var existing = meta.require(actor.tenant(), "study", edit.id(), Notebook.class);
			if (!allowed(actor, keys, existing, explorer.visibleQueries(actor))) throw SalesScope.denied();
			if (edit.revision() != existing.revision()) throw Metadata.conflict();
			if (edit.remove()) {
				meta.save(actor, "study", edit.id(), edit.revision(), null);
				return existing;
			}
		} else if (edit.remove() || edit.revision() != 0) throw SalesPlan.invalid();

		if (!Datasets.label(edit.title()) || edit.steps() == null || edit.steps().isEmpty() || edit.steps().size() > 8) throw SalesPlan.invalid();
		int index = 0;
		for (Step step : edit.steps()) {
			if (step == null || step.query() == null || step.chart() == null || !Set.of("TABLE", "BAR", "LINE").contains(step.chart()))
				throw SalesPlan.invalid();
			if (step.parent() != null && (step.parent() < 0 || step.parent() >= index) || step.batch() != null && step.batch().length() > 128)
				throw SalesPlan.invalid();
			index++;
			explorer.validate(actor, step.query());
		}
		// 仅保留已校验的查询条件。再次打开时按当时权限和批次重算，不保存数据快照。
		return meta.save(actor, "study", edit.id(), edit.revision(), new Notebook(edit.title(), edit.steps(), Instant.now()));
	}
}
