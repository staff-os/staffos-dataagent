
package io.staffos.dataagent;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Studies.Step;

@Service
class Guides {
	enum Kind {
		KNOWLEDGE, SKILL, RECOMMEND
	}

	enum Status {
		PENDING, PUBLISHED, RETURNED, DISABLED
	}

	record Guide(Kind kind, String title, String source, String metric, String model, Long org, List<Step> steps, Status status, Vocabulary.Article article, String evidence) {
	}

	record Submit(Kind kind, String title, String source, String metric, String study, Integer revision, Vocabulary.Article article, String turnId) {
	}

	record Review(String id, int revision, Status status) {
	}

	record Launch(String id, int revision) {
	}

	record Directory(List<Asset<Guide>> items, boolean review, List<String> reviewable) {
	}

	private final Metadata meta;
	private final Explorer explorer;
	private final Semantics semantics;
	private final Studies studies;
	private final Diagnosis diagnosis;
	private final Vocabulary vocabulary;
	private final Dialog dialog;

	Guides(Metadata meta, Explorer explorer, Semantics semantics, Studies studies, Diagnosis diagnosis, Vocabulary vocabulary, Dialog dialog) {
		this.vocabulary = vocabulary;
		this.dialog = dialog;
		this.meta = meta;
		this.explorer = explorer;
		this.semantics = semantics;
		this.studies = studies;
		this.diagnosis = diagnosis;
	}

	private void check(Actor a, Guide guide) {
		a.require("guide:read");
		var spec = semantics.active(a, guide.metric()).spec();
		if (!(spec.dataset() + "@" + spec.version()).equals(guide.model())) throw SalesScope.denied();
		if (guide.kind() == Kind.SKILL) {
			a.require("study:read");
			a.require("study:run");
			for (var step : guide.steps())
				explorer.validate(a, step.query());
		}
	}

	Directory directory(Actor a) {
		a.require("guide:read");
		boolean review = a.steward() && a.has("guide:review");
		var items = meta.list(a.tenant(), "guide", Guide.class).stream().filter(asset -> {
			var g = asset.body();
			if (!review && asset.owner() != a.uid() && (g.status() != Status.PUBLISHED || g.org() != null && !g.org().equals(a.org()))) return false;
			try {
				check(a, g);
				return true;
			} catch (ResponseStatusException e) {
				return false;
			}
		}).toList();
		var reviewable = items.stream().filter(asset -> review && asset.owner() != a.uid()).map(Asset::id).toList();
		return new Directory(items, review, reviewable);
	}

	Asset<Guide> submit(Actor a, Submit input) {
		a.require("guide:submit");
		if (input.kind() == null || !Datasets.label(input.title()) || !Datasets.label(input.source())) throw SalesPlan.invalid();
		var metric = input.metric();
		List<Step> steps = List.of();
		if (input.kind() == Kind.SKILL) {
			var path = studies.list(a).items().stream().filter(x -> x.id().equals(input.study())).findFirst().orElseThrow(SalesScope::denied);
			if (!Objects.equals(input.revision(), path.revision())) throw Metadata.conflict();
			steps = path.body().steps();
			metric = steps.get(0).query().metric();
		}
		if (input.kind() == Kind.RECOMMEND && a.org() == null) throw SalesPlan.invalid();
		var spec = semantics.active(a, metric).spec();
		if (input.kind() != Kind.KNOWLEDGE && (input.article() != null || input.turnId() != null)) throw SalesPlan.invalid();
		vocabulary.validate(input.article());
		String evidence = null;
		if (input.turnId() != null) {
			var origin = dialog.owned(a, input.turnId());
			var turn = origin.body();
			boolean same = metric.equals(turn.query().metric());
			if (input.article() == null || input.article().terms().isEmpty()
				|| !spec.dataset().equals(turn.dataset()) || spec.version() != turn.version()
				|| !Objects.equals(input.revision(), origin.revision())
				|| !(same ? "正确" : "指标错误").equals(turn.rating())) throw Metadata.conflict();
			evidence = same ? "来自本人已确认的问数结果" : "来自本人对指标错误的纠正";
		}
		var value = new Guide(input.kind(), input.title(), input.source(), metric, spec.dataset() + "@" + spec.version(),
			input.kind() == Kind.RECOMMEND ? a.org() : null, steps, Status.PENDING, input.article(), evidence);
		check(a, value);
		return meta.save(a, "guide", null, 0, value);
	}

	Asset<Guide> review(Actor a, Review update) {
		a.manage("guide:review");
		meta.lockCatalog(a.tenant());
		var item = meta.require(a.tenant(), "guide", update.id(), Guide.class);
		var g = item.body();
		if (item.owner() == a.uid()) throw SalesScope.denied();
		check(a, g);
		if (update.status() == null || !(g.status() == Status.PENDING && Set.of(Status.PUBLISHED, Status.RETURNED).contains(update.status())
			|| g.status() == Status.PUBLISHED && update.status() == Status.DISABLED)) throw Metadata.conflict();
		if (update.status() == Status.PUBLISHED) vocabulary.verifyUnique(a, g, semantics.library(a).current());
		return meta.save(a, "guide", item.id(), update.revision(),
			new Guide(g.kind(), g.title(), g.source(), g.metric(), g.model(), g.org(), g.steps(), update.status(), g.article(), g.evidence()));
	}

	private Guide approved(Actor a, Launch input) {
		var item = meta.require(a.tenant(), "guide", input.id(), Guide.class);
		var guide = item.body();
		if (guide.kind() != Kind.SKILL || guide.status() != Status.PUBLISHED || item.revision() != input.revision()) throw SalesScope.denied();
		check(a, guide);
		return guide;
	}

	List<Diagnosis.Analysis> run(Actor a, Launch input, Runnable verify) {
		a.require("guide:run");
		var guide = approved(a, input);
		var results = new java.util.ArrayList<Diagnosis.Analysis>();
		for (var step : guide.steps()) {
			verify.run();
			var result = diagnosis.run(a, step.query());
			if (step.batch() != null && !step.batch().equals(result.result().batch())) throw Metadata.conflict();
			results.add(result);
		}
		approved(a, input);
		return results;
	}
}
