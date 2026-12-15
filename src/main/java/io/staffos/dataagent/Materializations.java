package io.staffos.dataagent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Table;
import tools.jackson.databind.ObjectMapper;

@Component
class Materializations {
	record Request(String action, String id, int version, Integer revision, RefreshPolicy policy, String upstream) {
		Request(String action, String id, int version, Integer revision, RefreshPolicy policy) {
			this(action, id, version, revision, policy, null);
		}
	}

	record State(String batch, long rows, long buildMillis, Instant expires, long bytes, List<String> indexes, Long summaryRows,
			java.time.LocalDate fromDate, Long loaded, QualityReport quality) {
	}

	record Window(String field, java.time.LocalDate from, String batch) {
	}

	private static final long LIFETIME = 3600;
	private final java.time.Clock clock;
	private final ObjectMapper mapper;
	private final FileSources files;
	private final Semaphore builder = new Semaphore(1);
	private final Object[] locks = new Object[64];

	Materializations(FileSources files, ObjectMapper mapper, java.time.Clock clock) {
		this.clock = clock;
		this.files = files;
		this.mapper = mapper;
		java.util.Arrays.setAll(locks, i -> new Object());
	}

	// 按使用者、已授权列、行范围与每个上游的修订分区。不信任前端提供的任何快照标识。
	String key(Actor a, String id, int version, Definition d, Map<String,Integer> revisions) {
		if (!files.enabled() || !a.has("data:accelerate") || !a.has("data:preview") || "ledger".equals(d.source())) return null;
		try {
			var context = List.of(a.tenant(), a.uid(), id, version, d, revisions, a.scope().regions(), a.scope().channels(),
				a.codes().stream().sorted().toList(), String.valueOf(a.org()));
			return "mart_" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(context)));
		} catch (NoSuchAlgorithmException impossible) {
			throw new IllegalStateException(impossible);
		}
	}

	private Object lock(String key) {
		return locks[Math.floorMod(key.hashCode(), locks.length)];
	}

	private Path path(String key) {
		if (!key.matches("mart_[a-f0-9]{64}")) throw SalesScope.denied();
		return files.directory().resolve(key + ".mv.db");
	}

	private <T> T open(Path file, boolean read, Function<JdbcTemplate,T> action) {
		String url = "jdbc:h2:file:" + file.toString().replaceFirst("\\.mv\\.db$", "")
			+ ";DATABASE_TO_LOWER=TRUE;TRACE_LEVEL_FILE=0;CACHE_SIZE=8192;MAX_MEMORY_ROWS=4096"
			+ (read ? ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r" : "");
		try (var c = DriverManager.getConnection(url)) {
			var db = new JdbcTemplate(new SingleConnectionDataSource(c, true));
			db.setQueryTimeout(30);
			if (!read) c.setAutoCommit(false);
			return action.apply(db);
		} catch (SQLException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "物化库暂不可用");
		}
	}

	private State state(JdbcTemplate db, Path path) {
		try {
			var state = mapper.readValue(db.queryForObject("SELECT receipt FROM build_info", String.class), State.class);
			return new State(state.batch(), state.rows(), state.buildMillis(), state.expires(), Files.size(path), state.indexes(), state.summaryRows(), state.fromDate(), state.loaded(), state.quality());
		} catch (IOException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
	}

	<T> T read(String key, boolean sumsOnly, BiFunction<Table, String,T> action, Supplier<T> live) {
		if (key != null) synchronized (lock(key)) {
			Path p = path(key);
			if (Files.isRegularFile(p)) {
				T result = open(p, true, db -> {
					State state = state(db, p);
					if (!state.expires().isAfter(Instant.now())) return null;
					return action.apply(new Table(new NamedParameterJdbcTemplate(db), sumsOnly && state.summaryRows() != null ? "fact_sums" : "fact_snapshot", Warehouse.Engine.POSTGRESQL), state.batch());
				});
				if (result != null) return result;
				discard(p);
			}
		}
		return live.get();
	}

	State manage(String key, String action, Supplier<State> build) {
		if (key == null) throw SalesScope.denied();
		if ("refresh".equals(action) || "incremental".equals(action) || "checkQuality".equals(action)) {
			if (!builder.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
			try {
				reap();
				return build.get();
			} finally {
				builder.release();
			}
		}
		synchronized (lock(key)) {
			var p = path(key);
			if ("clear".equals(action)) {
				if (builder.availablePermits() == 0) throw Metadata.conflict();
				discard(p);
			} else if (!"status".equals(action)) throw SalesPlan.invalid();
			return Files.isRegularFile(p) ? open(p, true, db -> state(db, p)) : new State(null, 0, 0, null, 0, List.of(), null, null, null, null);
		}
	}

	Window window(String key, RefreshPolicy policy) {
		synchronized (lock(key)) {
			Path previous = path(key);
			if (!Files.isRegularFile(previous)) return null;
			return open(previous, true, db -> {
				var old = state(db, previous);
				if (!old.expires().isAfter(Instant.now())) return null;
				String column = Warehouse.Engine.POSTGRESQL.quote(policy.dateField());
				var last = db.queryForObject("SELECT MAX(" + column + ") FROM fact_snapshot", java.sql.Date.class);
				return last == null ? null : new Window(policy.dateField(), last.toLocalDate().minusDays(policy.days() - 1L), old.batch());
			});
		}
	}

	// 首次为既有快照增加合计规则时，从受控旧表补算同口径基线。
	// 快照到期或被清除后沿用最后一次成功的汇总，不能用失败批次覆盖。
	private QualityReport.Basis baseline(String key, RefreshPolicy policy, QualityReport.Basis accepted) {
		var rules = policy.quality();
		if (rules==null || rules.maxRowChange()==null && rules.drift()==null) return null;
		synchronized (lock(key)) {
			var p = path(key);
			if (!Files.isRegularFile(p)) return accepted;
			return open(p,true,db -> {
				var state = state(db,p);
				String field = rules.drift()==null ? null : rules.drift().field();
				if (accepted!=null && state.batch().equals(accepted.batch()) && java.util.Objects.equals(field,accepted.field()))
					return accepted;
				var total = field==null ? null : QualityReport.sum(db,Warehouse.Engine.POSTGRESQL.quote(field));
				return new QualityReport.Basis(state.batch(),state.rows(),field,total);
			});
		}
	}

	State build(String key, Definition d, Actor actor, Table source, long start, Window window, RefreshPolicy policy,
			QualityReport.Basis accepted, boolean trial, Runnable verify) {
		var target = path(key);
		var prior = baseline(key,policy,accepted);
		var temporary = path("mart_" + UUID.randomUUID().toString().replace("-", "") + key.substring(5,37));
		Path work = null;
		try {
			// 在进程私有的临时目录完成随机写和索引构建，持久卷只接收顺序复制。
			work = Files.createTempDirectory("analytics-mart-");
			if (Files.getFileStore(work).getUsableSpace() < 1024L * 1024 * 1024)
				throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE);
			var prepared = work.resolve("prepared.mv.db");
			if (window != null) synchronized (lock(key)) {
				if (!Files.isRegularFile(target)) throw Metadata.conflict();
				Files.copy(target, prepared);
			}
			var candidate = open(prepared, false, db -> {
				if (window != null) {
					var old = state(db, prepared);
					if (!window.batch().equals(old.batch()) || !old.expires().isAfter(Instant.now())) throw Metadata.conflict();
					for (int i = 0; i < old.indexes().size(); i++) db.execute("DROP INDEX scan_" + i);
					db.execute("DROP TABLE IF EXISTS fact_sums");
					db.execute("DROP TABLE build_info");
					db.execute("ALTER TABLE fact_snapshot RENAME TO previous_rows");
				}
				var keys = new LinkedHashSet<>(List.of("tenant_id","region","channel"));
				d.fields().forEach(f -> keys.add(f.key()));
				Table table = new Federation.Budget().copy(db, "fact_snapshot", source, keys, ScopedView.parameters(actor), window);
				long loaded = db.queryForObject("SELECT COUNT(*) FROM fact_snapshot", Long.class);
				if (window != null) {
					// 空日期总是重新读取。窗口以外保留原有行，窗口内删除的数据不会被拼回去。
					String column = table.quote(window.field());
					db.update("INSERT INTO fact_snapshot SELECT * FROM previous_rows WHERE " + column + " < ?", java.sql.Date.valueOf(window.from()));
					db.execute("DROP TABLE previous_rows");
				}
				String batch = trial ? null : "物化 " + clock.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
					+ " · " + UUID.randomUUID().toString().substring(0,8);
				var quality = QualityReport.evaluate(db,table,policy,prior,java.time.LocalDate.now(clock),batch);
				long rows = quality.candidate().rows();
				if (trial) return new State(null,rows,(System.nanoTime()-start)/1000000,null,0,List.of(),null,null,loaded,quality);
				if (!quality.passed()) {
					verify.run();
					throw new RefreshPolicy.Rejected(quality);
				}
				var indexes = d.fields().stream().filter(f -> f.role() == Warehouse.Role.TIME || f.role() == Warehouse.Role.DIMENSION)
					.sorted(java.util.Comparator.comparing(f -> f.role() != Warehouse.Role.TIME)).map(Warehouse.Field::key).limit(4).toList();
				for (int i = 0; i < indexes.size(); i++)
					db.execute("CREATE INDEX scan_" + i + " ON fact_snapshot (" + table.quote(indexes.get(i)) + ")");
				Long summaryRows = aggregate(db, d, table);
				db.execute("ANALYZE");
				var state = new State(batch, rows, (System.nanoTime() - start) / 1000000, Instant.now().plusSeconds(LIFETIME), 0, indexes, summaryRows, window == null ? null : window.from(), loaded,quality);
				db.execute("CREATE TABLE build_info(receipt VARCHAR NOT NULL)");
				db.update("INSERT INTO build_info VALUES (?)", mapper.writeValueAsString(state));
				db.execute("COMMIT");
				return state;
			});
			if (trial) {
				verify.run();
				return candidate;
			}
			Files.copy(prepared, temporary);
			// 新文件完整关闭并再次确认来源后切换。失败时不覆盖可用的上一版。
			verify.run();
			synchronized (lock(key)) {
				Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
				return open(target, true, db -> state(db, target));
			}
		} catch (IOException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		} finally {
			if (work != null) org.springframework.util.FileSystemUtils.deleteRecursively(work.toFile());
			discard(temporary);
		}
	}

	// 只为可加度量建立低基数汇总，维度、日期和权限列完整保留。
	private Long aggregate(JdbcTemplate db, Definition d, Table table) {
		var group = new LinkedHashSet<>(List.of("tenant_id", "region", "channel"));
		var sums = new java.util.ArrayList<String>();
		for (var f : d.fields()) {
			if (f.role() == Warehouse.Role.MEASURE) {
				String column = table.quote(f.key());
				sums.add("SUM(" + column + ") AS " + column);
			} else if (f.role() == Warehouse.Role.DIMENSION || f.role() == Warehouse.Role.TIME) group.add(f.key());
		}
		if (sums.isEmpty() || sums.size() > 12 || group.size() > 10) return null;
		String dimensions = group.stream().map(table::quote).collect(java.util.stream.Collectors.joining(","));
		long cardinality = db.queryForObject("SELECT COUNT(*) FROM (SELECT DISTINCT " + dimensions
			+ " FROM fact_snapshot LIMIT 16385) AS combinations", Long.class);
		if (cardinality > 16384) return null;
		db.execute("CREATE TABLE fact_sums AS SELECT " + dimensions + "," + String.join(",", sums)
			+ " FROM fact_snapshot GROUP BY " + dimensions);
		return cardinality;
	}

	private void reap() {
		try (var entries = Files.newDirectoryStream(files.directory(), "mart_*.mv.db")) {
			long used = 0;
			for (Path p : entries) {
				String name = p.getFileName().toString();
				if (!name.matches("mart_[a-f0-9]{64}\\.mv\\.db")) continue;
				synchronized (lock(name.substring(0,69))) {
					if (!Files.exists(p)) continue;
					if (Files.getLastModifiedTime(p).toInstant().plusSeconds(LIFETIME + 60).isBefore(Instant.now())) discard(p);
					else used += Files.size(p);
				}
			}
			if (used > 8L * 1024 * 1024 * 1024 || Files.getFileStore(files.directory()).getUsableSpace() < 1024L * 1024 * 1024)
				throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE);
		} catch (IOException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
	}

	private void discard(Path file) {
		try {
			Files.deleteIfExists(file);
		} catch (IOException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
	}
}
