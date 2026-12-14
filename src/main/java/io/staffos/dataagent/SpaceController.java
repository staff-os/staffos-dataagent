package io.staffos.dataagent;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

@RestController
class SpaceController {
	private final Spaces spaces;
	private final Metadata meta;
	private final StaffAccess access;

	SpaceController(Spaces spaces, Metadata meta, StaffAccess access) {
		this.spaces = spaces;
		this.meta = meta;
		this.access = access;
	}

	@ModelAttribute
	void cache(HttpServletResponse response) {
		response.setHeader("Cache-Control", "no-store");
	}

	@GetMapping("/spaces")
	Spaces.Directory directory(HttpServletRequest request) {
		return access.checked(request, spaces::directory);
	}

	@PostMapping("/spaces/change")
	Object change(HttpServletRequest request, @RequestBody Spaces.Change change) {
		return meta.atomic(() -> access.checked(request, a -> spaces.change(a, change)));
	}

	@PostMapping("/spaces/review")
	Object review(HttpServletRequest request, @RequestBody Spaces.Decision decision) {
		return meta.atomic(() -> access.checked(request, a -> spaces.review(a, decision)));
	}

	@PostMapping("/works")
	Object organize(HttpServletRequest request, @RequestBody Spaces.Work work) {
		return meta.atomic(() -> access.checked(request, a -> spaces.organize(a, work)));
	}
}
