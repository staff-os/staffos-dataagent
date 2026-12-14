package io.staffos.dataagent;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.StaffAccess.Policy;

@RestController
class DataController {
	private final Metadata meta;
	private final StaffAccess access;
	private final Datasets datasets;
	private final Warehouse warehouse;

	DataController(Metadata meta, StaffAccess access, Datasets datasets, Warehouse warehouse) {
		this.meta = meta;
		this.access = access;
		this.datasets = datasets;
		this.warehouse = warehouse;
	}

	record Selection(String id, int version) {
	}

	record Authorization(int revision, Policy policy) {
	}

	@ModelAttribute
	void cache(HttpServletResponse response) {
		response.setHeader("Cache-Control", "no-store");
	}

	@GetMapping("/data")
	Map<String, Object> list(HttpServletRequest request) {
		var actor = access.actor(request);
		actor.require("data:read");
		boolean manage = actor.steward() && actor.has("data:manage");
		boolean authorize = actor.steward() && actor.has("access:manage");
		var result = Map
			.<String, Object> of("canManage", manage, "canAuthorize", authorize, "canPreview", actor.has("data:preview"), "canProfile", actor.has("data:profile") && actor.has("data:preview"), "bindings",
				manage ? warehouse.bindings(actor.tenant()) : List.of(), "sources", manage ? datasets.sources(actor.tenant()) : List.of(), "datasets",
				datasets.visible(actor), "policies", authorize ? meta.list(actor.tenant(), "policy", Policy.class) : List.of(), "limits",
				authorize
					? Map.of("regions", actor.scope().regions(), "channels", actor.scope().channels(), "metrics", actor.scope().metrics(), "dimensions",
						actor.scope().dimensions())
					: Map.of());
		confirm(request, actor);
		return result;
	}

	@PostMapping("/data/profile")
	ScopedView.Profile profile(@RequestBody Selection selection, HttpServletRequest request) {
		return access.checked(request, actor -> {
			actor.require("data:read");
			var result = datasets.profile(actor, selection.id(), selection.version());
			datasets.published(actor, selection.id(), selection.version());
			return result;
		});
	}

	@PostMapping("/data/preview")
	Datasets.Preview preview(@RequestBody Selection selection, HttpServletRequest request) {
		var actor = access.actor(request);
		actor.require("data:read");
		var data = datasets.preview(actor, selection.id(), selection.version());
		confirm(request, actor);
		return data;
	}

	@PostMapping("/data/manage")
	Object manage(@RequestBody Datasets.Command command, HttpServletRequest request) {
		var actor = access.actor(request);
		actor.require("data:read");
		return meta.atomic(() -> {
			var result = datasets.manage(actor, command);
			confirm(request, actor);
			return result;
		});
	}

	@PostMapping("/data/access")
	Object authorize(@RequestBody Authorization grant, HttpServletRequest request) {
		var actor = access.actor(request);
		actor.manage("access:manage");
		var p = grant.policy();
		if (p == null || p.member() <= 0 || p.subject() == null || p.subject() == StaffAccess.Subject.USER && (p.member() == actor.uid() || access.bootstrap(actor.tenant(), p.member())))
			throw SalesPlan.invalid();
		var scope = actor.scope();
		if (p.enabled()) {
			p.resolve(actor.tenant(), actor.uid(), true, true, false);
			if (!scope.regions().containsAll(p.regions()) || !scope.channels().containsAll(p.channels()) || !scope.dimensions().containsAll(p.dimensions())
				|| !scope.metrics().containsAll(p.metrics())) throw SalesScope.denied();
			var ids = datasets.visible(actor).stream().filter(a -> a.body().published() != null).map(a -> a.id() + "@" + a.body().version()).toList();
			if (p.datasets() == null || !ids.containsAll(p.datasets()) || !p.datasets().isEmpty() && (p.metrics().size() != SalesPlan.Metric.values().length || p.dimensions().size() != SalesPlan.Dimension.values().length)) throw SalesScope.denied();
		} else {
			p = new Policy(p.subject(), p.member(), false, List.of(), List.of(), List.of(), List.of(), List.of());
		}
		confirm(request, actor);
		return meta.save(actor, "policy", p.id(), grant.revision(), p);
	}

	private void confirm(HttpServletRequest request, Actor actor) {
		if (!Objects.equals(actor, access.actor(request))) throw SalesScope.denied();
	}

	@ExceptionHandler(DataAccessException.class)
	ResponseEntity<Void> unavailable() {
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
	}
}
