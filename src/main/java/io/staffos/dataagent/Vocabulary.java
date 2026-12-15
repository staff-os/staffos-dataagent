package io.staffos.dataagent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Component;

import io.staffos.dataagent.Guides.Guide;
import io.staffos.dataagent.Guides.Status;
import io.staffos.dataagent.Semantics.Release;
import io.staffos.dataagent.StaffAccess.Actor;

@Component
class Vocabulary {
	record Article(String explanation, List<String> terms, String example) {
	}

	record Citation(String title, String source, String metric, int revision, String explanation, String example) {
	}

	record Match(String text, String term, Citation citation, boolean ambiguous) {
	}

	private final Metadata meta;

	Vocabulary(Metadata meta) {
		this.meta = meta;
	}

	void validate(Article article) {
		if (article == null) return;
		if (article.explanation() == null || article.explanation().isBlank() || article.explanation().length() > 3000
			|| article.terms() == null || article.terms().size() > 12
			|| article.example() != null && article.example().length() > 180) throw SalesPlan.invalid();
		var seen = new HashSet<String>();
		for (var term : article.terms()) {
			if (term == null || !term.matches("[\\p{L}0-9_]{2,32}") || !seen.add(term)
				|| Set.of("今天","本月","上周","去年","合计","区域","渠道","同比","环比","线上","线下").contains(term)) throw SalesPlan.invalid();
		}
	}

	// 同一模型内的词条独占名称，避免覆盖既有指标的名称和别名。
	void verifyUnique(Actor a, Guide guide, List<Release> metrics) {
		if (guide.article() == null || guide.article().terms().isEmpty()) return;
		var reserved = new HashSet<String>();
		for (var r : metrics) {
			if (!guide.model().equals(r.spec().dataset() + "@" + r.spec().version())) continue;
			reserved.add(r.spec().name());
			reserved.addAll(r.spec().aliases());
		}
		for (var asset : meta.list(a.tenant(), "guide", Guide.class)) {
			var g = asset.body();
			if (g.status() == Status.PUBLISHED && g.article() != null && guide.model().equals(g.model())) reserved.addAll(g.article().terms());
		}
		if (guide.article().terms().stream().anyMatch(reserved::contains)) throw Metadata.conflict();
	}

	Match lookup(Actor actor, String text, List<Release> metrics) {
		var empty = new Match(text, null, null, false);
		if (!actor.has("guide:read")) return empty;
		var matches = new ArrayList<Match>();
		for (var a : meta.list(actor.tenant(), "guide", Guide.class)) {
			var g = a.body();
			if (g.kind() != Guides.Kind.KNOWLEDGE || g.status() != Status.PUBLISHED || g.article() == null) continue;
			var metric = metrics.stream().filter(r -> r.key().equals(g.metric())).findFirst().orElse(null);
			if (metric == null || !g.model().equals(metric.spec().dataset()+"@"+metric.spec().version())) continue;
			var article = g.article();
			for (var term : article.terms()) {
				if (!text.contains(term)) continue;
				if (metrics.stream().anyMatch(r -> !r.key().equals(g.metric()) && (text.contains(r.spec().name())
					|| r.spec().aliases().stream().anyMatch(text::contains)))) return new Match(text, null, null, true);
				var citation = new Citation(g.title(), g.source(), g.metric(), a.revision(), article.explanation(), article.example());
				matches.add(new Match(text.replace(term, metric.spec().name()), term, citation, false));
			}
		}
		if (matches.isEmpty()) return empty;
		if (matches.stream().map(m -> m.citation().metric()).distinct().count() > 1) return new Match(text, null, null, true);
		return matches.stream().max(java.util.Comparator.comparingInt(m -> m.term().length())).orElseThrow();
	}
}
