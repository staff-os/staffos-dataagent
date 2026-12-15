package io.staffos.dataagent;

import java.util.function.Function;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;
import io.staffos.dataagent.StaffAccess.Actor;

@RestController
class MetricController {
	private final Semantics semantics;
	private final StaffAccess access;
	private final Metadata meta;
	private final Explorer explorer;
	private final SemanticAssistant assistant;
	private final MetricVersions versions;
	private final MetricFilterTrials filters;

	MetricController(Semantics semantics, StaffAccess access, Metadata meta, Explorer explorer, SemanticAssistant assistant, MetricVersions versions, MetricFilterTrials filters) {
		this.filters = filters;
		this.versions = versions;
		this.assistant = assistant;
		this.semantics = semantics;
		this.access = access;
		this.meta = meta;
		this.explorer = explorer;
	}

	@ModelAttribute
	void cache(HttpServletResponse response) {
		response.setHeader("Cache-Control", "no-store");
	}

	@GetMapping(value="/metrics", params="!upgrades")
	Semantics.Library list(HttpServletRequest request) {
		return access.checked(request, semantics::library);
	}

	@PostMapping("/metrics/suggest")
	Object suggest(@RequestBody SemanticAssistant.Input input, HttpServletRequest request) {
		return access.checked(request, actor -> assistant.suggest(actor, input));
	}

	@PostMapping(value="/metrics/trial",params="filters=true")
	MetricFilterTrials.Report conditions(@RequestBody MetricFilterTrials.Input input, HttpServletRequest request) {
		return access.checked(request, actor -> filters.preview(actor,input));
	}

	@PostMapping(value="/metrics/trial",params="!filters")
	Explorer.Comparison trial(@RequestBody Explorer.Trial input, HttpServletRequest request) {
		return access.checked(request, actor -> explorer.trial(actor, input));
	}

	@PostMapping("/metrics/edit")
	Object edit(@RequestBody Semantics.Edit edit, HttpServletRequest request) {
		return write(request, actor -> {
			if ("versionImpact".equals(edit.action())) {
				if (edit.restore()!=null || edit.spec()!=null) throw SalesPlan.invalid();
				return versions.preview(actor,edit.id(),edit.revision(),edit.target(),false);
			}
			if (edit.target()!=null) throw SalesPlan.invalid();
			return "diagnose".equals(edit.action()) ? semantics.inspect(actor, edit) : semantics.edit(actor, edit);
		});
	}

	@PostMapping("/metrics/review")
	Object review(@RequestBody Semantics.Review review, HttpServletRequest request) {
		return write(request, actor -> {
			if ("versionImpact".equals(review.action()) || "isolateVersion".equals(review.action())) {
				if (review.approve()!=null || review.acknowledgeRatio()!=null) throw SalesPlan.invalid();
				if ("isolateVersion".equals(review.action()))
					return versions.isolate(actor,review.id(),review.revision(),review.target(),review.evidence());
				if (review.evidence()!=null) throw SalesPlan.invalid();
				return versions.preview(actor,review.id(),review.revision(),review.target(),true);
			}
			if (review.target()!=null) throw SalesPlan.invalid();
			return "diagnose".equals(review.action()) ? semantics.inspect(actor, review) : semantics.review(actor, review);
		});
	}

	private Object write(HttpServletRequest request, Function<Actor, Object> action) {
		return meta.atomic(() -> access.checked(request, actor -> {
			actor.require("data:read");
			actor.require("metric:read");
			return action.apply(actor);
		}));
	}

	@PostMapping("/explore/verify")
	Explorer.Verification verify(@RequestBody Explorer.Query query, HttpServletRequest request) {
		return access.checked(request, actor -> explorer.verify(actor, query));
	}

	@PostMapping("/explore")
	Explorer.Result run(@RequestBody Explorer.Query query, HttpServletRequest request) {
		return access.checked(request, actor -> explorer.run(actor, query));
	}
}
