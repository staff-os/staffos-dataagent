package io.staffos.dataagent;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.FileLayout.Choice;
import io.staffos.dataagent.FileLayout.Profile;
import io.staffos.dataagent.FileLayout.Sample;
import io.staffos.dataagent.FileSources.Parsed;
import io.staffos.dataagent.FileTableReader.Issue;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Engine;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** 预检只保留短期文件摘要。确认时重新读取相同文件并消耗一次凭证。 */
@Service
class FileIntake {
	record Options(String name, Engine engine, String region, String channel, int sheet, Integer header,
		String action, String layout, String proof) {}
	record Preview(List<String> sheets, int rows, List<Profile> columns, List<Sample> samples, List<Issue> issues,
		int errors, String proof) {}
	private record Ticket(long tenant, long user, String fingerprint, Instant expires) {}

	private final LinkedHashMap<String, Ticket> tickets = new LinkedHashMap<>();
	private final Semaphore slots = new Semaphore(2);
	private final Metadata meta;
	private final Datasets datasets;
	private final FileSources files;
	private final ObjectMapper mapper;
	private final Clock clock;

	FileIntake(Metadata meta, Datasets datasets, FileSources files, ObjectMapper mapper, Clock clock) {
		this.meta = meta;
		this.datasets = datasets;
		this.files = files;
		this.mapper = mapper;
		this.clock = clock;
	}

	Object execute(Actor actor, Options o, MultipartFile file, Runnable recheck) throws IOException {
		actor.require("data:read");
		actor.manage("data:manage");
		actor.require("data:import");
		if (!files.enabled()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		if (!actor.scope().regions().contains(o.region()) || !actor.scope().channels().contains(o.channel())) throw SalesScope.denied();
		if (!Datasets.label(o.name()) || file.getSize() > FileSources.MAX_BYTES) throw SalesPlan.invalid();
		boolean preview = "preview".equals(o.action());
		boolean commit = "confirm".equals(o.action());
		// 原调用方只接受首行标题和自动识别的完整字段，不能指定列规则或跳过校验。
		if (o.action() != null && !preview && !commit || o.action() == null && (o.header() != null || o.layout() != null)
			|| commit != (o.proof() != null) || commit && o.proof().length() != 36) throw SalesPlan.invalid();
		if (!slots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
		try (var input = file.getInputStream()) {
			return process(actor, o, file.getOriginalFilename(), input.readNBytes(FileSources.MAX_BYTES + 1), recheck, preview, commit);
		} finally {
			slots.release();
		}
	}

	private Object process(Actor actor, Options o, String filename, byte[] bytes, Runnable recheck, boolean preview, boolean commit) {
		int header = o.header() == null ? 1 : o.header();
		var sheets = new ArrayList<String>();
		Parsed parsed;
		try {
			parsed = FileTableReader.read(o.engine(), filename, bytes, o.sheet(), header, sheets);
		} catch (FileTableReader.Problem e) {
			if (!preview) throw e;
			recheck.run();
			return new Preview(sheets, 0, List.of(), List.of(), List.of(e.issue), 1, null);
		}
		var check = FileLayout.check(parsed, header, choices(o.layout()), actor.has("data:profile"));
		if (preview || commit) {
			var fingerprint = sha(mapper.writeValueAsBytes(List.of(o.engine(), o.name(), o.region(), o.channel(),
				o.sheet(), header, check.choices(), sha(bytes))));
			if (preview) {
				var samples = actor.has("data:preview") ? FileLayout.samples(parsed) : List.<Sample>of();
				recheck.run();
				var proof = check.errors() == 0 ? issue(actor, fingerprint) : null;
				return new Preview(sheets, parsed.snapshot().rows(), check.columns(), samples, check.issues(), check.errors(), proof);
			}
			if (check.errors() != 0) throw Metadata.conflict();
			consume(actor, o.proof(), fingerprint);
		}
		var staged = files.stageParsed(actor, FileLayout.project(parsed, check), o.region(), o.channel());
		try {
			return meta.atomic(() -> {
				var source = datasets.registerFile(actor, staged, o.name());
				recheck.run();
				return source;
			});
		} catch (RuntimeException e) {
			files.discard(staged.key());
			throw e;
		}
	}

	private Choice[] choices(String json) {
		if (json == null) return null;
		if (json.length() > 16384) throw SalesPlan.invalid();
		try {
			var reader = mapper.readerFor(tools.jackson.databind.JsonNode.class)
				.with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
				.with(tools.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
			tools.jackson.databind.JsonNode root = reader.readValue(json);
			if (root == null || !root.isArray() || root.size() > 48) throw SalesPlan.invalid();
			for (var item : root) {
				if (!item.isObject() || item.size() != 4 || !item.path("key").isString() || !item.path("name").isString()
					|| !item.path("kind").isString() || !item.path("include").isBoolean()
					|| !List.of("TEXT", "NUMBER", "DATE").contains(item.path("kind").asString()))
					throw SalesPlan.invalid();
			}
			return mapper.treeToValue(root, Choice[].class);
		} catch (JacksonException e) {
			throw SalesPlan.invalid();
		}
	}

	private static String sha(byte[] data) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	synchronized String issue(Actor actor, String fingerprint) {
		var now = clock.instant();
		tickets.values().removeIf(t -> !t.expires().isAfter(now));
		var own = tickets.entrySet().stream().filter(e -> e.getValue().user() == actor.uid()
			&& e.getValue().tenant() == actor.tenant()).toList();
		if (own.size() >= 8) tickets.remove(own.get(0).getKey());
		if (tickets.size() >= 256) tickets.remove(tickets.keySet().iterator().next());
		String key = UUID.randomUUID().toString();
		tickets.put(key, new Ticket(actor.tenant(), actor.uid(), fingerprint, now.plusSeconds(600)));
		return key;
	}

	synchronized void consume(Actor actor, String proof, String fingerprint) {
		var ticket = tickets.get(proof);
		if (ticket == null || ticket.user() != actor.uid() || ticket.tenant() != actor.tenant()
			|| !ticket.expires().isAfter(clock.instant()) || !ticket.fingerprint().equals(fingerprint))
			throw Metadata.conflict();
		tickets.remove(proof);
	}
}
