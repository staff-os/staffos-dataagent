package io.staffos.dataagent;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

@RestController
class DialogController {
	private final Dialog dialog;
	private final StaffAccess access;

	DialogController(Dialog dialog, StaffAccess access) {
		this.dialog = dialog;
		this.access = access;
	}

	@ModelAttribute
	void cache(HttpServletResponse response) {
		response.setHeader("Cache-Control", "no-store");
	}

	@GetMapping("/dialog")
	Dialog.History history(HttpServletRequest request) {
		return access.checked(request, dialog::history);
	}

	@PostMapping("/dialog/ask")
	Dialog.Reply ask(@RequestBody Dialog.Ask query, HttpServletRequest request) {
		return access.checked(request, actor -> dialog.ask(actor, query, () -> {
			if (!actor.equals(access.actor(request))) throw SalesScope.denied();
		}));
	}

	@PostMapping("/dialog/rate")
	Metadata.Asset<Dialog.Turn> rate(@RequestBody Dialog.Feedback rate, HttpServletRequest request) {
		return access.checked(request, actor -> dialog.feedback(actor, rate));
	}
}
