package io.staffos.dataagent;

import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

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
	private final Settings config;
	private final String demoRegions;
	private final RemoteJson remote;
	private final ObjectMapper mapper;

	StaffAccess(Settings config, @Value("${dataagent.demo.regions}") String demoRegions, RemoteJson remote, ObjectMapper mapper) {
		this.config = config;
		this.demoRegions = demoRegions;
		this.remote = remote;
		this.mapper = mapper;
	}

	SalesScope current(HttpServletRequest request) {
		if (config.demo()) return SalesScope.demo(demoRegions);
		if ("POST".equals(request.getMethod())
			&& (!config.origin().toString().equals(request.getHeader("Origin")) || !"1".equals(request.getHeader("X-Analytics-Request"))))
			throw SalesScope.denied();

		Cookie[] cookies = request.getCookies();
		var sessions = Arrays.stream(cookies == null ? new Cookie[0] : cookies).filter(c -> "STAFFOS_SID".equals(c.getName())).toList();
		if (sessions.size() != 1 || !sessions.get(0).getValue().matches("[a-zA-Z0-9_-]{1,128}")) throw unauthorized();
		String session = sessions.get(0).getValue();
		if (!session.equals(request.getHeader("X-Platform-Session-Id"))) throw unauthorized();

		// 单独构建回查请求，不能把原请求的其他 Cookie、身份头或令牌转交上游。
		JsonNode result = remote.send(HttpRequest.newBuilder(config.gateway().resolve("/auth/me")).timeout(Duration.ofSeconds(4))
			.header("Cookie", "STAFFOS_SID=" + session).GET().build(), true);
		JsonNode context = result.path("data");
		JsonNode user = context.path("user");
		if (result.path("code").asInt(-1) != 200 || user.path("pwdMustChange").asBoolean(true) || !user.path("pwdMustChange").isBoolean()
			|| user.path("locked").asBoolean(false) || !user.path("enabled").asBoolean(true)
			|| expired(user.path("accountExpireAt"))) throw unauthorized();
		long tenant = identity(user.path("tenantId"), request.getHeader("X-Platform-Tenant-Id"));
		long uid = identity(user.path("userId"), request.getHeader("X-Platform-User-Id"));
		boolean product = false;
		for (JsonNode item : context.path("products")) {
			if ("analytics".equals(item.path("productKey").asString(""))) product = true;
		}
		Set<String> codes = new HashSet<>();
		for (JsonNode item : context.path("permissions"))
			codes.add(item.asString(""));
		boolean query = codes.contains("analytics:query:run");
		if (!product || !context.path("products").isArray() || !context.path("permissions").isArray()
			|| !codes.containsAll(Set.of("analytics:entry", "analytics:catalog:read")) || !query && !codes.contains("analytics:dashboard:render")) {
			throw SalesScope.denied();
		}
		try {
			var matches = Arrays.stream(mapper.readValue(config.policy().toFile(), Grant[].class)).filter(g -> g.tenantId() == tenant && g.userId() == uid)
				.toList();
			if (matches.size() != 1) throw SalesScope.denied();
			return matches.get(0).resolve(query, codes.contains("analytics:dashboard:render"), query && codes.contains("analytics:chat:ask"));
		} catch (ResponseStatusException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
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
