package io.staffos.dataagent;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

/** 保留原作品接口和网关权限。升级请求只能携带作品标识、修订及校验凭证。 */
@RestController
class WorkUpgradeController {
	private final StaffAccess access;
	private final WorkUpgrades upgrades;

	WorkUpgradeController(StaffAccess access, WorkUpgrades upgrades) {
		this.access = access;
		this.upgrades = upgrades;
	}

	@ModelAttribute
	void cache(HttpServletResponse response) {
		response.setHeader("Cache-Control", "no-store");
	}

	@GetMapping(value="/metrics",params="upgrades=true")
	WorkUpgrades.Page list(@RequestParam(defaultValue="0") int page, HttpServletRequest request) {
		return access.checked(request, actor -> upgrades.list(actor,page));
	}

	@PostMapping(value="/boards/save",params="upgrade=true")
	WorkUpgrades.Trial board(@RequestBody WorkUpgrades.Command input, HttpServletRequest request) {
		return run(request,WorkUpgrades.Kind.BOARD,input);
	}

	@PostMapping(value="/studies/save",params="upgrade=true")
	WorkUpgrades.Trial study(@RequestBody WorkUpgrades.Command input, HttpServletRequest request) {
		return run(request,WorkUpgrades.Kind.STUDY,input);
	}

	@PostMapping(value="/reports/subscribe",params="upgrade=true")
	WorkUpgrades.Trial subscription(@RequestBody WorkUpgrades.Command input, HttpServletRequest request) {
		return run(request,WorkUpgrades.Kind.SUBSCRIPTION,input);
	}

	private WorkUpgrades.Trial run(HttpServletRequest request, WorkUpgrades.Kind kind, WorkUpgrades.Command input) {
		var actor = access.actor(request);
		return upgrades.run(actor,kind,input,access.recheck(request,actor));
	}
}
