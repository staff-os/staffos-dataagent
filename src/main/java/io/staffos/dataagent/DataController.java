
package io.staffos.dataagent;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.StaffAccess.Policy;

@RestController
class DataController {
	private final SourceMigration migration;
	private final ModelRevisions revisions;
	private final SourceIntake intake;
	private final Credentials credentials;
	private final SourceInventory inventory;
	private final RefreshPlans plans;
	private final ServiceSchedules schedules;
	private final ServiceIdentity identity;
	private final Metadata meta;
	private final StaffAccess access;
	private final Datasets datasets;
	private final Warehouse warehouse;
	private final FileSources files;
	private final FileIntake fileIntake;

	DataController(Metadata meta, StaffAccess access, Datasets datasets, Warehouse warehouse, FileSources files, FileIntake fileIntake, RefreshPlans plans, SourceInventory inventory, ServiceSchedules schedules, ServiceIdentity identity, SourceIntake intake, Credentials credentials, ModelRevisions revisions, SourceMigration migration) {
		this.migration = migration;
		this.revisions = revisions;
		this.intake = intake;
		this.credentials = credentials;
		this.schedules = schedules;
		this.identity = identity;
		this.inventory = inventory;
		this.plans = plans;
		this.meta = meta;
		this.access = access;
		this.datasets = datasets;
		this.warehouse = warehouse;
		this.files = files;
		this.fileIntake = fileIntake;
	}

	record Selection(String id, int version) {
	}

	record Authorization(int revision, Policy policy, String requestId, Integer requestRevision) {
	}

	@ModelAttribute
	void cache(HttpServletResponse response) {
		response.setHeader("Cache-Control", "no-store");
	}

	@GetMapping("/data")
	Map<String, Object> list(HttpServletRequest request) {
		var actor = access.actor(request);
		actor.require("data:read");
		boolean manage = datasets.editor(actor);
		boolean publish = datasets.reviewer(actor);
		boolean authorize = actor.steward() && actor.has("access:manage");
		var result = new LinkedHashMap<String, Object>();
		result.put("canManage", manage);
		result.put("canRollback",manage && identity.enabled());
		result.put("canSchedule", manage && actor.has("data:profile") && actor.has("data:preview") && actor.has("data:accelerate") && files.enabled() && identity.enabled());
		result.put("canAccelerate", actor.has("data:accelerate") && actor.has("data:preview") && files.enabled());
		result.put("canDirectConnect", manage && datasets.canDirect());
		boolean imports = manage && actor.has("data:import") && files.enabled();
		result.put("canImport", imports);
		result.put("importScope", imports ? Map.of("regions", actor.scope().regions(), "channels", actor.scope().channels()) : Map.of());
		result.put("canPublish", publish);
		result.put("canAuthorize", authorize);
		result.put("canPreview", actor.has("data:preview"));
		result.put("canProfile", actor.has("data:profile") && actor.has("data:preview"));
		result.put("bindings", manage ? warehouse.bindings(actor.tenant()) : List.of());
		result.put("sources", manage ? datasets.sources(actor.tenant()) : List.of());
		if (manage) {
			var alerts = new LinkedHashMap<String, String>();
			var sources = datasets.sources(actor.tenant());
			for (var item : meta.list(actor.tenant(), SourceWatch.KIND, SourceWatch.Watch.class)) {
				var value = item.body();
				var label = value.failures() > 0 ? "连续失败 " + value.failures() + " 次" :
					!value.changes().isEmpty() ? "字段变化 " + value.changes().size() + " 项" : null;
				if (label != null && sources.stream().anyMatch(s -> s.id().equals(item.id())
					&& s.revision() == value.sourceRevision() && !s.body().disabled())) alerts.put(item.id(), label);
			}
			result.put("alerts", alerts);
		}
		result.put("checks", manage ? datasets.checks(actor) : Map.of());
		result.put("datasets", datasets.visible(actor));
		result.put("modelDefinitions", datasets.authorized(actor));
		result.put("versions", authorize ? datasets.grantable(actor) : List.of());
		result.put("retirable", publish ? datasets.retirable(actor) : Map.of());
		result.put("policies", authorize ? meta.list(actor.tenant(), "policy", Policy.class) : List.of());
		result.put("limits", authorize ? Map.of("regions", actor.scope().regions(), "channels", actor.scope().channels(), "metrics", actor.scope().metrics(),
			"dimensions", actor.scope().dimensions()) : Map.of());
		confirm(request, actor);
		return result;
	}

	@PostMapping(value = "/data/import", consumes = "multipart/form-data")
	Object upload(@RequestParam("file") MultipartFile file, @RequestParam("name") String name, @RequestParam("engine") Warehouse.Engine engine,
		@RequestParam("region") String region, @RequestParam("channel") String channel, @RequestParam(name = "sheet", defaultValue = "1") int sheet,
		@RequestParam(name = "header", required = false) Integer header, @RequestParam(name = "action", required = false) String action,
		@RequestParam(name = "layout", required = false) String layout, @RequestParam(name = "proof", required = false) String proof,
		MultipartHttpServletRequest request) throws IOException {
		var actor = access.actor(request);
		var keys = List.of("name", "engine", "region", "channel", "sheet", "header", "action", "layout", "proof");
		if (request.getMultiFileMap().size() != 1 || request.getFiles("file").size() != 1
			|| request.getParameterMap().entrySet().stream().anyMatch(p -> !keys.contains(p.getKey()) || p.getValue().length != 1))
			throw SalesPlan.invalid();
		var options = new FileIntake.Options(name, engine, region, channel, sheet, header, action, layout, proof);
		return fileIntake.execute(actor, options, file, () -> confirm(request, actor));
	}

	@PostMapping("/data/accelerate")
	Object accelerate(@RequestBody Materializations.Request command, HttpServletRequest request) {
		return access.checked(request, actor -> command.action() != null && command.action().startsWith("service")
			? schedules.manage(actor, command, access.recheck(request, actor))
			: plans.manage(actor, command, access.recheck(request, actor)));
	}

	record ProfileCheck(String id, int version, ScanPlan.Trial plan) {}

	@PostMapping("/data/profile")
	Object profile(@RequestBody ProfileCheck selection, HttpServletRequest request) {
		return access.checked(request, actor -> {
			actor.require("data:read");
			if (selection.plan()!=null) return datasets.diagnose(actor,selection.id(),selection.version(),selection.plan());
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
		datasets.published(actor, selection.id(), selection.version());
		confirm(request, actor);
		return data;
	}

	@PostMapping("/data/manage")
	Object manage(@RequestBody Datasets.Command command, HttpServletRequest request) {
		var actor = access.actor(request);
		actor.require("data:read");
		if ("compareVersions".equals(command.action()) || "trialVersions".equals(command.action())) {
			actor.manage("data:manage");
			var result = revisions.compare(actor,command.id(),command.revision(),command.version(),"trialVersions".equals(command.action()));
			confirm(request,actor);
			return result;
		}
		if (command.migration() != null || SourceMigration.handles(command.action()))
			return migration.handle(actor, command, () -> confirm(request, actor));
		if ("previewIntake".equals(command.action()) || "applyIntake".equals(command.action()))
			return intake.handle(actor, command.batch(), "applyIntake".equals(command.action()), () -> confirm(request, actor));
		if ("checkCredential".equals(command.action()) || "rotateCredential".equals(command.action()))
			return credentials.handle(actor, command, () -> confirm(request, actor));
		return meta.atomic(() -> {
			var result = "inventory".equals(command.action()) ? inventory.read(actor) : datasets.manage(actor, command);
			confirm(request, actor);
			return result;
		});
	}

	@PostMapping("/data/publish")
	Object publish(@RequestBody Datasets.Review command, HttpServletRequest request) {
		var actor = access.actor(request);
		actor.require("data:read");
		if ("compareVersions".equals(command.action()) || "trialVersions".equals(command.action())) {
			actor.manage("data:publish");
			var result = revisions.compare(actor,command.id(),command.revision(),command.version(),"trialVersions".equals(command.action()));
			confirm(request,actor);
			return result;
		}
		if ("reviewInputs".equals(command.action())) {
			var result = migration.review(actor, command);
			confirm(request, actor);
			return result;
		}
		if ("preflight".equals(command.action())) {
			var result = datasets.preflight(actor, command);
			confirm(request, actor);
			return result;
		}
		if ("impact".equals(command.action())) {
			var result = datasets.impact(actor, command);
			confirm(request, actor);
			return result;
		}
		return meta.atomic(() -> {
			var result = datasets.review(actor, command);
			confirm(request, actor);
			return result;
		});
	}

	@PostMapping("/data/access")
	Object authorize(@RequestBody Authorization grant, HttpServletRequest request) {
		var actor = access.actor(request);
		actor.manage("access:manage");
		return meta.atomic(() -> savePolicy(grant, request, actor));
	}

	private Object savePolicy(Authorization grant, HttpServletRequest request, Actor actor) {
		meta.lockCatalog(actor.tenant());
		var p = grant.policy();
		if (p == null || p.member() <= 0 || p.subject() == null
			|| p.subject() == StaffAccess.Subject.USER && (p.member() == actor.uid() || access.bootstrap(actor.tenant(), p.member())))
			throw SalesPlan.invalid();
		var scope = actor.scope();
		if (p.enabled()) {
			p.resolve(actor.tenant(), actor.uid(), true, true, false);
			if (!scope.regions().containsAll(p.regions()) || !scope.channels().containsAll(p.channels()) || !scope.dimensions().containsAll(p.dimensions())
				|| !scope.metrics().containsAll(p.metrics())) throw SalesScope.denied();
			var versions = datasets.grantable(actor).stream().collect(java.util.stream.Collectors.toMap(Datasets.Version::ref, v -> v));
			if (p.datasets() == null || p.datasets().stream().anyMatch(ref -> !versions.containsKey(ref) || !versions.get(ref).legacy())
				|| !p.datasets().isEmpty()
					&& (p.metrics().size() != SalesPlan.Metric.values().length || p.dimensions().size() != SalesPlan.Dimension.values().length)
				|| p.modelFields().size() > 100) throw SalesScope.denied();
			for (var item : p.modelFields().entrySet()) {
				var available = versions.get(item.getKey());
				var fields = item.getValue();
				if (available == null || available.legacy() || fields == null || fields.isEmpty() || fields.size() > available.fields().size()
					|| fields.stream().distinct().count() != fields.size()
					|| !available.fields().stream().map(Warehouse.Field::key).toList().containsAll(fields)) throw SalesScope.denied();
			}
		} else {
			p = new Policy(p.subject(), p.member(), false, List.of(), List.of(), List.of(), List.of(), List.of(), Map.of());
		}
		if (grant.requestId() != null) {
			actor.manage("request:review");
			if (!p.enabled() || p.subject() != StaffAccess.Subject.USER || grant.requestRevision() == null) throw SalesPlan.invalid();
			Requests.approve(meta, actor, grant.requestId(), grant.requestRevision(), p.member());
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
