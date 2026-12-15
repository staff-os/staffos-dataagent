package io.staffos.dataagent;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import io.staffos.dataagent.StaffAccess.Actor;
import tools.jackson.databind.ObjectMapper;

@Component
class ServiceIdentity {
	private final DataSettings.Settings config;
	private final ObjectMapper mapper;
	private final SchedulingAccess permissions;

	ServiceIdentity(DataSettings.Settings config, ObjectMapper mapper, SchedulingAccess permissions) {
		this.permissions = permissions;
		this.config = config;
		this.mapper = mapper;
	}

	private SalesScope limits(long tenant, long uid) {
		if (config.demo()) throw SalesScope.denied();
		var grants = Arrays.stream(mapper.readValue(config.policy().toFile(), SalesScope.Grant[].class))
			.filter(g -> g.tenantId() == tenant && g.userId() == uid).toList();
		if (grants.size() != 1) throw SalesScope.denied();
		return grants.get(0).resolve(false, false, false);
	}

	// 独立的内部身份仅可为一份已批准的模型生成快照，无平台会话、管理权限或通用查询权限。
	Actor worker(long tenant, ServiceSchedules.Plan p) {
		if (p.reviewer() == null || p.reviewer() == p.applicant()) throw SalesScope.denied();
		permissions.check(tenant,p);
		for (long uid : List.of(p.applicant(), p.reviewer())) {
			var scope = limits(tenant, uid);
			if (!scope.regions().containsAll(p.regions()) || !scope.channels().containsAll(p.channels())) throw SalesScope.denied();
		}
		var scope = new SalesScope(tenant, -1, p.regions(), p.channels(), List.of(SalesPlan.Metric.NET),
			List.of(SalesPlan.Dimension.REGION), false, false, false);
		return new Actor(scope, null, Set.of("analytics:data:read", "analytics:data:accelerate", "analytics:data:preview",
			"analytics:data:profile","grant:"+p.grant()), List.of(), false, Map.of(p.ref(), p.fields()));
	}

	boolean enabled() { return !config.demo(); }
}
