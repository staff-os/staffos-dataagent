package io.staffos.dataagent;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Binding;
import io.staffos.dataagent.Warehouse.Engine;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Table;
import jakarta.annotation.PreDestroy;

@Component
class FileSources {
	static final String PREFIX = "upload_";
	static final String VIEW = "imported";
	static final int MAX_BYTES = 2 * 1024 * 1024;
	private static final int MAX_SOURCES = 24;
	private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(FileSources.class);

	enum Kind {
		TEXT("VARCHAR(512)"), NUMBER("DECIMAL(38,10)"), DATE("DATE");

		final String sql;

		Kind(String sql) {
			this.sql = sql;
		}

		Object value(String raw) {
			if (raw.isEmpty()) return null;
			return switch (this) {
				case NUMBER -> new BigDecimal(raw);
				case DATE -> LocalDate.parse(raw);
				case TEXT -> raw;
			};
		}
	}

	record Column(String key, String label, Kind kind) {
	}

	record Snapshot(Engine engine, String sheet, int rows, List<Column> columns, String checksum) {
		Snapshot(Engine engine, String sheet, int rows, List<Column> columns) {
			this(engine, sheet, rows, columns, null);
		}
	}

	record Parsed(Snapshot snapshot, List<List<String>> rows, List<Integer> numbers) {
	}

	record Staged(String key, Snapshot snapshot) {
	}

	private final Metadata meta;
	private final Path root;
	private final boolean temporary;

	FileSources(Metadata meta, DataSettings.Settings settings, Environment env) throws IOException {
		this.meta = meta;
		String configured = env.getProperty("dataagent.files.path");
		temporary = settings.demo() && configured == null;
		root = temporary ? Files.createTempDirectory("dataagent-files-").toRealPath()
			: configured == null ? null : Path.of(configured).toRealPath();
		if (root != null && (!Files.isDirectory(root) || !Files.isWritable(root) || root.toString().contains(";")))
			throw new IllegalArgumentException("文件数据目录不可用");
	}

	Path directory() {
		return root;
	}

	boolean enabled() {
		return root != null;
	}

	static boolean isBinding(String key) {
		return key != null && key.startsWith(PREFIX);
	}

	List<Binding> bindings(long tenant) {
		if (!enabled()) return List.of();
		return meta.list(tenant, "file-source", Snapshot.class).stream()
			.map(a -> new Binding(tenant, a.id(), a.body().engine(), "", List.of(VIEW))).toList();
	}

	Snapshot snapshot(long tenant, String binding) {
		return enabled() && isBinding(binding) ? meta.require(tenant, "file-source", binding, Snapshot.class).body() : null;
	}

	<T> T use(long tenant, String binding, String view, Function<Table, T> query) {
		var source = snapshot(tenant, binding);
		if (!VIEW.equals(view) || source == null) throw SalesScope.denied();
		try {
			var file = root.resolve(binding + ".mv.db");
			if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
				|| source.checksum() != null && !source.checksum().equals(checksum(file)))
				throw new Warehouse.ConnectionUnavailable();
		} catch (IOException e) {
			throw new Warehouse.ConnectionUnavailable();
		}
		try (var conn = DriverManager.getConnection(url(binding) + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r", "sa", "")) {
			var jdbc = new JdbcTemplate(new SingleConnectionDataSource(conn, true));
			jdbc.setQueryTimeout(15);
			return query.apply(new Table(new NamedParameterJdbcTemplate(jdbc), VIEW, Engine.H2));
		} catch (SQLException | DataAccessException e) {
			throw new Warehouse.ConnectionUnavailable();
		}
	}

	List<Field> fields(long tenant, String binding, List<Field> physical) {
		var snapshot = snapshot(tenant, binding);
		if (snapshot == null) return physical;
		var labels = snapshot.columns().stream().collect(Collectors.toMap(Column::key, Column::label));
		return physical.stream().map(f -> new Field(f.key(), labels.getOrDefault(f.key(), f.name()), f.role(), f.type())).toList();
	}

	Staged stage(Actor actor, Engine engine, String filename, InputStream input, int sheet, String region, String channel) {
		if (!enabled()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		if (!actor.scope().regions().contains(region) || !actor.scope().channels().contains(channel)) throw SalesScope.denied();
		return stageParsed(actor, parse(engine, filename, input, sheet), region, channel);
	}

	Staged stageParsed(Actor actor, Parsed parsed, String region, String channel) {
		if (!enabled()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		if (!actor.scope().regions().contains(region) || !actor.scope().channels().contains(channel)) throw SalesScope.denied();
		String key = PREFIX + UUID.randomUUID().toString().replace("-", "");
		try (var conn = DriverManager.getConnection(url(key), "sa", "")) {
			write(conn, parsed, actor.tenant(), region, channel);
		} catch (SQLException e) {
			discard(key);
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
		try {
			var spec = parsed.snapshot();
			String hash = checksum(root.resolve(key + ".mv.db"));
			return new Staged(key, new Snapshot(spec.engine(), spec.sheet(), spec.rows(), spec.columns(), hash));
		} catch (IOException e) {
			discard(key);
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
	}

	// 摘要取自关闭后的只读 H2 文件，不能用用户上传前的原始文件摘要替代。
	static String checksum(Path path) throws IOException {
		try (var input = Files.newInputStream(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
			var sha = java.security.MessageDigest.getInstance("SHA-256");
			byte[] buffer = new byte[65536];
			for (int n; (n = input.read(buffer)) != -1;) sha.update(buffer, 0, n);
			return java.util.HexFormat.of().formatHex(sha.digest());
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	void register(Actor actor, Staged staged) {
		if (meta.list(actor.tenant(), "file-source", Snapshot.class).size() >= MAX_SOURCES)
			throw new ResponseStatusException(HttpStatus.CONFLICT, "文件连接数量已达上限");
		meta.save(actor, "file-source", staged.key(), 0, staged.snapshot());
	}

	void delete(Actor actor, String key) {
		if (!enabled()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		var asset = meta.require(actor.tenant(), "file-source", key, Snapshot.class);
		meta.save(actor, "file-source", key, asset.revision(), null);
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override public void afterCommit() { discard(key); }
		});
	}

	void discard(String key) {
		try {
			Files.deleteIfExists(root.resolve(key + ".mv.db"));
		} catch (IOException e) {
			LOG.warn("文件连接清理失败，批次 {}", key);
		}
	}

	@PreDestroy
	void close() throws IOException {
		if (!temporary) return;
		try (var entries = Files.newDirectoryStream(root, PREFIX + "*.mv.db")) {
			for (Path entry : entries) Files.deleteIfExists(entry);
		}
		try (var entries = Files.newDirectoryStream(root, "mart_*.mv.db")) {
			for (Path entry : entries) Files.deleteIfExists(entry);
		}
		Files.deleteIfExists(root);
	}

	private String url(String key) {
		if (!key.matches(PREFIX + "[0-9a-f]{32}")) throw SalesScope.denied();
		// 路径和表名只使用服务端生成的批次键，不使用上传文件名。
		return "jdbc:h2:file:" + root.resolve(key) + ";TRACE_LEVEL_FILE=0";
	}

	private static void write(Connection conn, Parsed parsed, long tenant, String region, String channel) throws SQLException {
		var columns = parsed.snapshot().columns();
		String definitions = columns.stream().map(c -> c.key() + " " + c.kind().sql).collect(Collectors.joining(","));
		try (var statement = conn.createStatement()) {
			statement.execute("CREATE TABLE " + VIEW + " (tenant_id BIGINT NOT NULL,region VARCHAR(48) NOT NULL,channel VARCHAR(48) NOT NULL," + definitions + ")");
		}
		conn.setAutoCommit(false);
		try (var insert = conn.prepareStatement("INSERT INTO " + VIEW + " VALUES (" + "?,".repeat(columns.size() + 2) + "?)")) {
			for (var row : parsed.rows()) {
				insert.setLong(1, tenant);
				insert.setString(2, region);
				insert.setString(3, channel);
				for (int i = 0; i < columns.size(); i++) insert.setObject(i + 4, columns.get(i).kind().value(row.get(i)));
				insert.addBatch();
			}
			insert.executeBatch();
			conn.commit();
		}
	}

	static Parsed parse(Engine engine, String filename, InputStream input, int sheet) {
		try {
			return FileTableReader.read(engine, filename, input.readNBytes(MAX_BYTES+1), sheet, 1, new ArrayList<>());
		} catch (IOException e) {
			throw SalesPlan.invalid();
		}
	}
}
