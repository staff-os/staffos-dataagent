
package io.staffos.dataagent;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.StaffAccess.Actor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

// 仅连接部署方指定的只读活动日历。工具输入限起止日，不发送问题、业务数值、身份和筛选。
@Service
class CalendarEvidence {
	record Status(boolean available, boolean enabled) {
	}

	record Switch(boolean enabled) {
	}

	record Evidence(String source, String description) {
	}

	private static final String VERSION = "2025-06-18";
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();
	private final ObjectMapper mapper;
	private final Metadata meta;
	private final Explorer explorer;
	private final URI endpoint;
	private final long tenant;

	CalendarEvidence(ObjectMapper mapper, Metadata meta, Explorer explorer, DataSettings.Settings settings,
		@Value("${dataagent.calendar.endpoint:}") String endpoint, @Value("${dataagent.calendar.tenant:-1}") long tenant) {
		this.mapper = mapper;
		this.meta = meta;
		this.explorer = explorer;
		this.tenant = tenant;
		this.endpoint = endpoint.isBlank() || settings.demo() ? null : URI.create(endpoint);
		if (this.endpoint != null && (this.endpoint.getHost() == null || !Set.of("http", "https").contains(this.endpoint.getScheme())
			|| this.endpoint.getUserInfo() != null || this.endpoint.getQuery() != null || this.endpoint.getFragment() != null || tenant < 0))
			throw new IllegalArgumentException("请指定只读日历服务及所属租户");
	}

	private String id(Actor a) {
		return "calendar-" + a.uid();
	}

	Status status(Actor a) {
		a.require("calendar:read");
		boolean available = endpoint != null && tenant == a.tenant();
		return new Status(available, available && meta.find(a.tenant(), "calendar", id(a), Switch.class).map(x -> x.body().enabled()).orElse(false));
	}

	Status enable(Actor a, Switch update) {
		a.require("calendar:enable");
		if (!status(a).available()) throw SalesScope.denied();
		var previous = meta.find(a.tenant(), "calendar", id(a), Switch.class);
		meta.save(a, "calendar", id(a), previous.map(Metadata.Asset::revision).orElse(0), update);
		return status(a);
	}

	Evidence fetch(Actor a, Explorer.Query plan, Runnable verify) {
		a.require("calendar:call");
		if (!status(a).enabled()) throw SalesScope.denied();
		explorer.validate(a, plan);
		if (plan.start() == null || plan.end() == null) throw SalesPlan.invalid();
		try {
			var session = new Client();
			var intro = session.post(1, "initialize",
				Map.of("protocolVersion", VERSION, "capabilities", Map.of(), "clientInfo", Map.of("name", "DataAgent", "version", "1.24.0")));
			if (!VERSION.equals(intro.path("protocolVersion").asString()) || !intro.path("capabilities").has("tools")) throw unavailable();
			session.post(null, "notifications/initialized", Map.of());
			var tools = session.post(2, "tools/list", Map.of()).path("tools");
			boolean found = false;
			for (var tool : tools)
				if ("activity_calendar".equals(tool.path("name").asString()) && tool.path("annotations").path("readOnlyHint").asBoolean(false)) found = true;
			if (!found) throw unavailable();
			verify.run();
			if (!status(a).enabled()) throw SalesScope.denied();
			var data = session
				.post(3, "tools/call",
					Map.of("name", "activity_calendar", "arguments", Map.of("start", plan.start().toString(), "endExclusive", plan.end().toString())))
				.path("structuredContent");
			if (!data.path("source").isString() || !data.path("description").isString()) throw unavailable();
			String source = data.path("source").asString(), description = data.path("description").asString();
			if (!Datasets.label(source) || description.isBlank() || description.length() > 400) throw unavailable();
			if (!status(a).enabled()) throw SalesScope.denied();
			explorer.validate(a, plan);
			return new Evidence(source, description);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw unavailable();
		} catch (IOException | tools.jackson.core.JacksonException e) {
			throw unavailable();
		}
	}

	private static ResponseStatusException unavailable() {
		return new ResponseStatusException(HttpStatus.BAD_GATEWAY);
	}

	private class Client {
		private String session;

		JsonNode post(Integer id, String method, Map<String, Object> params) throws IOException, InterruptedException {
			var message = new HashMap<String, Object>();
			message.put("jsonrpc", "2.0");
			message.put("method", method);
			message.put("params", params);
			if (id != null) message.put("id", id);
			var req = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(4)).header("Accept", "application/json, text/event-stream")
				.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(message)));
			if (!Integer.valueOf(1).equals(id)) req.header("MCP-Protocol-Version", VERSION);
			if (session != null) req.header("Mcp-Session-Id", session);
			var res = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
			if (id == null && res.statusCode() == 202) return null;
			if (id == null || res.statusCode() != 200 || res.body().length > 262144
				|| !res.headers().firstValue("content-type").orElse("").startsWith("application/json")) throw unavailable();
			if (id == 1) session = res.headers().firstValue("Mcp-Session-Id").orElse(null);
			var body = mapper.readTree(res.body());
			if (!"2.0".equals(body.path("jsonrpc").asString()) || body.path("id").asInt(-1) != id || body.has("error") || !body.path("result").isObject()
				|| body.path("result").path("isError").asBoolean(false)) throw unavailable();
			return body.path("result");
		}
	}
}
