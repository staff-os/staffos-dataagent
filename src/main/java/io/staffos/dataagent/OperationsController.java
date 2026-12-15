package io.staffos.dataagent;

import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

@RestController
class OperationsController {
	private final Jobs jobs;
	private final StaffAccess access;
	private final Models models;
	private final OpsLog log;
	private final ResultCache cache;
	private final LedgerCapacity capacity;
	private final Metadata meta;

	OperationsController(Jobs jobs, StaffAccess access, Models models, OpsLog log, ResultCache cache, Metadata meta, LedgerCapacity capacity) {
		this.capacity = capacity;
		this.jobs = jobs;
		this.access = access;
		this.models = models;
		this.log = log;
		this.cache = cache;
		this.meta = meta;
	}

	@ModelAttribute
	void cache(HttpServletResponse response) {
		response.setHeader("Cache-Control", "no-store");
	}

	@GetMapping("/operations")
	Object operations(HttpServletRequest request) {
		return access.checked(request, actor -> {
			actor.manage("ops:read");
			return Map.of("models", models.directory(actor), "events", log.recent(actor.tenant()), "totals", log.totals(actor.tenant()),
				"queue", jobs.stats(), "cache", cache.stats(), "ledger", capacity.stats());
		});
	}

	@PostMapping("/operations/model")
	Object model(@RequestBody Models.Switch update, HttpServletRequest request) {
		return meta.atomic(() -> access.checked(request, a -> models.change(a, update)));
	}

	@PostMapping("/jobs")
	Jobs.Id submit(@RequestBody Explorer.Query plan, HttpServletRequest request) {
		return access.checked(request, a -> jobs.submit(a, plan, access.recheck(request, a)));
	}

	@PostMapping("/jobs/status")
	Jobs.Status status(@RequestBody Jobs.Id id, HttpServletRequest request) {
		return access.checked(request, a -> jobs.status(a, id, false));
	}

	@PostMapping("/jobs/cancel")
	Jobs.Status cancel(@RequestBody Jobs.Id id, HttpServletRequest request) {
		return access.checked(request, a -> jobs.status(a, id, true));
	}
}
