
package io.staffos.dataagent;

import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import io.staffos.dataagent.SalesPlan.Metric;
import io.staffos.dataagent.SalesPlan.Dimension;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.DataSettings.Settings;
import io.staffos.dataagent.SalesScope.Grant;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
class StaffAccess {
	private static final Set<String> DEMO_FEATURES = Set.of("analytics:guide:read", "analytics:guide:submit", "analytics:guide:review", "analytics:guide:run",
		"analytics:calendar:read", "analytics:calendar:enable", "analytics:calendar:call", "analytics:task:feedback", "analytics:task:read",
		"analytics:task:run", "analytics:task:cancel", "analytics:request:read", "analytics:request:submit", "analytics:request:review",
		"analytics:request:reject", "analytics:usage:read", "analytics:data:read", "analytics:data:manage", "analytics:data:import", "analytics:data:publish",
		"analytics:data:preview", "analytics:data:profile", "analytics:data:accelerate", "analytics:study:read", "analytics:study:run", "analytics:study:attribute", "analytics:study:tree", "analytics:study:edit", "analytics:access:manage",
		"analytics:metric:read", "analytics:metric:edit", "analytics:metric:trial", "analytics:metric:suggest", "analytics:metric:publish", "analytics:explore:run", "analytics:explore:verify", "analytics:chat:history", "analytics:chat:plan",
		"analytics:run:rate", "analytics:board:read", "analytics:board:render", "analytics:board:edit", "analytics:board:preview", "analytics:space:read", "analytics:space:manage",
		"analytics:space:approve", "analytics:work:organize", "analytics:report:read", "analytics:report:run", "analytics:report:export",
		"analytics:report:subscribe", "analytics:ops:read", "analytics:model:manage", "analytics:run:submit", "analytics:run:read", "analytics:run:cancel");

	private final Settings config;
	private final Metadata meta;
	private final String demoRegions;
	private final RemoteJson remote;
	private final ObjectMapper mapper;

	StaffAccess(Settings config, @Value("${dataagent.demo.regions}") String demoRegions, RemoteJson remote, ObjectMapper mapper, Metadata meta) {
		this.meta = meta;
		this.config = config;
		this.demoRegions = demoRegions;
		this.remote = remote;
		this.mapper = mapper;
	}

	record Actor(SalesScope scope, Long org, Set<String> codes, List<String> datasets, boolean steward, Map<String, List<String>> modelFields) {
		Actor(SalesScope scope, Long org, Set<String> codes, List<String> datasets, boolean steward) {
			this(scope, org, codes, datasets, steward, Map.of());
		}

		boolean has(String code) {
			return codes.contains("analytics:" + code);
		}

		void require(String code) {
			if (!has(code)) throw SalesScope.denied();
		}

		void manage(String code) {
			if (!steward) throw SalesScope.denied();
			require(code);
		}

		long tenant() {
			return scope.tenantId();
		}

		long uid() {
			return scope.userId();
		}
	}

	enum Subject {
		USER, ORG
	}

	record Policy(Subject subject, long member, boolean enabled, List<String> regions, List<String> channels,
		List<Metric> metrics, List<Dimension> dimensions, List<String> datasets, Map<String, List<String>> modelFields) {
		Policy {
			if (modelFields == null) modelFields = Map.of();
		}

		String id() {
			return subject + "-" + member;
		}

		SalesScope resolve(long tenant, long user, boolean query, boolean render, boolean ask) {
			if (!enabled) throw SalesScope.denied();
			return new SalesScope(tenant, user, regions, channels, metrics, dimensions, query, render, ask);
		}
	}

	SalesScope current(HttpServletRequest request) {
		return actor(request).scope();
	}

	Actor actor(HttpServletRequest request) {
		if (config.demo()) {
			var demo = new Actor(SalesScope.demo(demoRegions), null, DEMO_FEATURES, List.of(), true);
			request.setAttribute(Actor.class.getName(), demo);
			return demo;
		}
		var verified = resolve(principal(request));
		request.setAttribute(Actor.class.getName(), verified);
		return verified;
	}

	// 尚未取得数据许可时，只允许用已验证的平台身份申请，不能构造查询身份。
	record Principal(long tenant, long uid, Long org, Set<String> codes) {
		void require(String code) {
			if (!codes.contains("analytics:" + code)) throw SalesScope.denied();
		}
	}

	Principal principal(HttpServletRequest request) {
		if (config.demo()) {
			var a = actor(request);
			return new Principal(a.tenant(), a.uid(), a.org(), a.codes());
		}
		if ("POST".equals(request.getMethod())
			&& (!config.origin().toString().equals(request.getHeader("Origin")) || !"1".equals(request.getHeader("X-Analytics-Request"))))
			throw SalesScope.denied();

		Cookie[] cookies = request.getCookies();
		var sessions = Arrays.stream(cookies == null ? new Cookie[0] : cookies).filter(c -> "STAFFOS_SID".equals(c.getName())).toList();
		if (sessions.size() != 1 || !sessions.get(0).getValue().matches("[a-zA-Z0-9_-]{1,128}")) throw unauthorized();
		String session = sessions.get(0).getValue();
		if (!session.equals(request.getHeader("X-Platform-Session-Id"))) throw unauthorized();

		return identify(session, request.getHeader("X-Platform-Tenant-Id"), request.getHeader("X-Platform-User-Id"));
	}

	// 任务队列只在内存持有短期证明，不保留 Servlet 请求对象。
	Runnable recheck(HttpServletRequest request, Actor actor) {
		if (config.demo()) return () -> {
		};
		String sid = request.getHeader("X-Platform-Session-Id");
		return () -> {
			if (!actor.equals(resolve(identify(sid, Long.toString(actor.tenant()), Long.toString(actor.uid()))))) throw SalesScope.denied();
		};
	}

	private Principal identify(String session, String tenantHeader, String userHeader) {
		// 单独构建回查请求，不能把原请求的其他 Cookie、身份头或令牌转交上游。
		JsonNode result = remote.send(HttpRequest.newBuilder(config.gateway().resolve("/auth/me")).timeout(Duration.ofSeconds(4))
			.header("Cookie", "STAFFOS_SID=" + session).GET().build(), true);
		JsonNode context = result.path("data");
		JsonNode user = context.path("user");
		if (result.path("code").asInt(-1) != 200 || user.path("pwdMustChange").asBoolean(true) || !user.path("pwdMustChange").isBoolean()
			|| user.path("locked").asBoolean(false) || !user.path("enabled").asBoolean(true) || expired(user.path("accountExpireAt"))) throw unauthorized();
		long tenant = identity(user.path("tenantId"), tenantHeader);
		long uid = identity(user.path("userId"), userHeader);
		boolean product = false;
		for (JsonNode item : context.path("products")) {
			if ("analytics".equals(item.path("productKey").asString(""))) product = true;
		}
		Set<String> codes = new HashSet<>();
		for (JsonNode item : context.path("permissions"))
			codes.add(item.asString(""));
		if (!product || !context.path("products").isArray() || !context.path("permissions").isArray()
			|| !codes.containsAll(Set.of("analytics:entry", "analytics:catalog:read"))) {
			throw SalesScope.denied();
		}
		Long org = user.path("primaryOrgId").isIntegralNumber() ? user.path("primaryOrgId").asLong() : null;
		return new Principal(tenant, uid, org, Set.copyOf(codes));
	}

	private Actor resolve(Principal p) {
		long tenant = p.tenant(), uid = p.uid();
		Long org = p.org();
		var codes = p.codes();
		boolean query = codes.contains("analytics:query:run");
		if (!query && !codes.contains("analytics:dashboard:render")) throw SalesScope.denied();
		try {
			var matches = Arrays.stream(mapper.readValue(config.policy().toFile(), Grant[].class)).filter(g -> g.tenantId() == tenant && g.userId() == uid)
				.toList();
			if (matches.size() > 1) throw SalesScope.denied();
			boolean render = codes.contains("analytics:dashboard:render");
			boolean ask = query && codes.contains("analytics:chat:ask");
			if (!matches.isEmpty()) {
				return new Actor(matches.get(0).resolve(query, render, ask), org, Set.copyOf(codes), List.of(), true);
			}
			// 用户策略优先于主组织策略，显式停用不回退到组织授权。
			var policy = meta.find(tenant, "policy", "USER-" + uid, Policy.class);
			if (policy.isEmpty() && org != null) policy = meta.find(tenant, "policy", "ORG-" + org, Policy.class);
			var scope = policy.orElseThrow(SalesScope::denied).body().resolve(tenant, uid, query, render, ask);
			var body = policy.get().body();
			return new Actor(scope, org, Set.copyOf(codes), List.copyOf(body.datasets()), false, body.modelFields());
		} catch (ResponseStatusException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
	}

	boolean bootstrap(long tenant, long user) {
		return !config.demo()
			&& Arrays.stream(mapper.readValue(config.policy().toFile(), Grant[].class)).anyMatch(g -> g.tenantId() == tenant && g.userId() == user);
	}

	<T> T checked(HttpServletRequest request, java.util.function.Function<Actor, T> action) {
		var actor = actor(request);
		var result = action.apply(actor);
		if (!actor.equals(actor(request))) throw SalesScope.denied();
		return result;
	}

	void confirm(HttpServletRequest request, SalesScope previous) {
		if (!config.demo() && !previous.equals(current(request))) throw SalesScope.denied();
	}

	private static boolean expired(JsonNode date) {
		if (date.isNull()) return false;
		try {
			return !Instant.parse(date.asString("")).isAfter(Instant.now());
		} catch (java.time.format.DateTimeParseException e) {
			return true;
		}
	}

	private static long identity(JsonNode id, String header) {
		if (!id.isIntegralNumber() || !id.canConvertToLong() || id.asLong() < 0 || !Long.toString(id.asLong()).equals(header)) throw unauthorized();
		return id.asLong();
	}

	private static ResponseStatusException unauthorized() {
		return new ResponseStatusException(HttpStatus.UNAUTHORIZED);
	}
}
