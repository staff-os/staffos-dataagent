package io.staffos.dataagent;

import java.util.List;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

@RestController
class BoardController {
	private final Boards boards;
	private final StaffAccess access;

	BoardController(Boards boards, StaffAccess access) {
		this.boards = boards;
		this.access = access;
	}

	@ModelAttribute
	void cache(HttpServletResponse response) {
		response.setHeader("Cache-Control", "no-store");
	}

	@GetMapping("/boards")
	Boards.Directory list(HttpServletRequest request) {
		return access.checked(request, boards::directory);
	}

	@PostMapping("/boards/preview")
	List<Explorer.Result> preview(@RequestBody Boards.Board board, HttpServletRequest request) {
		return access.checked(request, actor -> boards.preview(actor, board));
	}

	@PostMapping(value="/boards/save", params="!upgrade")
	Metadata.Asset<Boards.Board> save(@RequestBody Boards.Save save, HttpServletRequest request) {
		return access.checked(request, actor -> boards.save(actor, save));
	}

	@PostMapping("/boards/render")
	List<Explorer.Result> render(@RequestBody Boards.Render render, HttpServletRequest request) {
		return access.checked(request, actor -> boards.render(actor, render));
	}
}
