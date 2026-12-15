package io.staffos.dataagent;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

@RestController
class StudyController {
	private final StaffAccess access;
	private final Studies studies;
	private final Diagnosis diagnosis;
	private final Metadata meta;
	private final Attribution attribution;
	private final MetricTrees trees;

	StudyController(StaffAccess access, Studies studies, Diagnosis diagnosis, Metadata meta, Attribution attribution, MetricTrees trees) {
		this.trees = trees;
		this.attribution = attribution;
		this.access = access;
		this.studies = studies;
		this.diagnosis = diagnosis;
		this.meta = meta;
	}

	@ModelAttribute
	void preventCache(HttpServletResponse response) {
		response.setHeader("Cache-Control", "no-store");
	}

	@GetMapping("/studies")
	Studies.Shelf list(HttpServletRequest request) {
		return access.checked(request, studies::list);
	}

	@PostMapping("/studies/run")
	Diagnosis.Analysis run(@RequestBody Explorer.Query query, HttpServletRequest request) {
		return access.checked(request, actor -> diagnosis.run(actor, query));
	}

	@PostMapping("/studies/tree")
	MetricTrees.Report tree(@RequestBody MetricTrees.Input input, HttpServletRequest request) {
		return access.checked(request, actor -> trees.run(actor, input));
	}

	@PostMapping("/studies/attribute")
	Attribution.Report attribute(@RequestBody Attribution.Input input, HttpServletRequest request) {
		return access.checked(request, actor -> attribution.run(actor, input));
	}

	@PostMapping(value="/studies/save", params="!upgrade")
	Metadata.Asset<Studies.Notebook> save(@RequestBody Studies.Edit edit, HttpServletRequest request) {
		return meta.atomic(() -> access.checked(request, actor -> studies.save(actor, edit)));
	}
}
