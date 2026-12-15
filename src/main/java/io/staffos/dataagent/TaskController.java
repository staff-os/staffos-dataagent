
package io.staffos.dataagent;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

@RestController
class TaskController {
	private final StaffAccess access;
	private final AnalysisRuns runs;
	private final Requests requests;
	private final Metadata meta;
	private final ModelBudget budget;
	private final Guides guides;
	private final CalendarEvidence calendar;

	TaskController(StaffAccess access, AnalysisRuns runs, Requests requests, Metadata meta, ModelBudget budget, Guides guides, CalendarEvidence calendar) {
		this.guides = guides;
		this.calendar = calendar;
		this.budget = budget;
		this.access = access;
		this.runs = runs;
		this.requests = requests;
		this.meta = meta;
	}

	@ModelAttribute
	void noCache(HttpServletResponse response) {
		response.setHeader("Cache-Control", "no-store");
	}

	@GetMapping("/guides")
	Object guides(HttpServletRequest request) {
		return access.checked(request, guides::directory);
	}

	@PostMapping("/guides/submit")
	Object submitGuide(@RequestBody Guides.Submit input, HttpServletRequest request) {
		return meta.atomic(() -> access.checked(request, a -> guides.submit(a, input)));
	}

	@PostMapping("/guides/review")
	Object reviewGuide(@RequestBody Guides.Review input, HttpServletRequest request) {
		return meta.atomic(() -> access.checked(request, a -> guides.review(a, input)));
	}

	@PostMapping("/guides/run")
	Object runGuide(@RequestBody Guides.Launch input, HttpServletRequest request) {
		return access.checked(request, a -> guides.run(a, input, access.recheck(request, a)));
	}

	@GetMapping("/calendar")
	Object calendar(HttpServletRequest request) {
		return access.checked(request, calendar::status);
	}

	@PostMapping("/calendar/enable")
	Object enableCalendar(@RequestBody CalendarEvidence.Switch update, HttpServletRequest request) {
		return meta.atomic(() -> access.checked(request, a -> calendar.enable(a, update)));
	}

	@PostMapping("/calendar/call")
	Object evidence(@RequestBody Explorer.Query plan, HttpServletRequest request) {
		return access.checked(request, a -> calendar.fetch(a, plan, access.recheck(request, a)));
	}

	@PostMapping("/tasks/feedback")
	Object feedback(@RequestBody AnalysisRuns.Rating rating, HttpServletRequest request) {
		return meta.atomic(() -> access.checked(request, a -> runs.rate(a, rating)));
	}

	@GetMapping("/usage")
	Object usage(HttpServletRequest request) {
		return access.checked(request, a -> {
			a.require("usage:read");
			return budget.balance(a.scope());
		});
	}

	@GetMapping("/tasks")
	Object list(HttpServletRequest request) {
		return access.checked(request, runs::list);
	}

	@PostMapping("/tasks/run")
	Object run(@RequestBody AnalysisRuns.Input input, HttpServletRequest request) {
		return access.checked(request, a -> runs.run(a, input, access.recheck(request, a)));
	}

	@PostMapping("/tasks/cancel")
	Object cancel(@RequestBody Jobs.Id id, HttpServletRequest request) {
		return access.checked(request, a -> {
			runs.cancel(a, id.id());
			return true;
		});
	}

	@GetMapping("/requests")
	Object mine(HttpServletRequest request) {
		var p = access.principal(request);
		var result = requests.mine(p);
		if (!p.equals(access.principal(request))) throw SalesScope.denied();
		return result;
	}

	@PostMapping("/requests")
	Object submit(@RequestBody Requests.Change change, HttpServletRequest request) {
		return meta.atomic(() -> {
			var p = access.principal(request);
			var result = requests.change(p, change);
			if (!p.equals(access.principal(request))) throw SalesScope.denied();
			return result;
		});
	}

	@GetMapping("/requests/inbox")
	Object inbox(HttpServletRequest request) {
		return access.checked(request, requests::inbox);
	}

	@PostMapping("/requests/reject")
	Object reject(@RequestBody Requests.Change change, HttpServletRequest request) {
		return meta.atomic(() -> access.checked(request, a -> requests.reject(a, change)));
	}
}
