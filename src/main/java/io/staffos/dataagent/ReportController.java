package io.staffos.dataagent;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
class ReportController {
	private final Reports reports;
	private final StaffAccess access;

	ReportController(Reports reports, StaffAccess access) {
		this.reports = reports;
		this.access = access;
	}

	@ModelAttribute
	void cache(HttpServletResponse response) {
		response.setHeader("Cache-Control", "no-store");
	}

	@GetMapping("/reports")
	Reports.Directory list(HttpServletRequest request) {
		return access.checked(request, reports::directory);
	}

	@PostMapping("/reports/run")
	Reports.Report run(@RequestBody Reports.Input input, HttpServletRequest request) {
		return access.checked(request, a -> reports.run(a, input));
	}

	@PostMapping(value="/reports/subscribe", params="!upgrade")
	Object subscribe(@RequestBody Reports.Update update, HttpServletRequest request) {
		return access.checked(request, a -> reports.subscribe(a, update));
	}

	record Export(Reports.Input input, String format) {
	}

	@PostMapping("/reports/export")
	ResponseEntity<byte[]> export(@RequestBody Export export, HttpServletRequest request) {
		return access.checked(request, a -> {
			a.require("report:export");
			if (export.input() == null || !("docx".equals(export.format()) || "xlsx".equals(export.format()))) throw SalesPlan.invalid();
			var report = reports.run(a, export.input());
			boolean excel = export.format().equals("xlsx");
			return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=report." + export.format())
				.header("Content-Type", "application/vnd.openxmlformats-officedocument." + (excel ? "spreadsheetml.sheet" : "wordprocessingml.document"))
				.body(ReportFile.encode(report, excel));
		});
	}
}
