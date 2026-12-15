package io.staffos.dataagent;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.zip.ZipInputStream;

import org.apache.commons.csv.CSVFormat;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row.MissingCellPolicy;
import org.apache.poi.ss.usermodel.WorkbookFactory;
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
	private static final int MAX_ROWS = 10_000;
	private static final int MAX_COLUMNS = 48;
	private static final int MAX_VALUE = 512;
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

	record Snapshot(Engine engine, String sheet, int rows, List<Column> columns) {
	}

	record Parsed(Snapshot snapshot, List<List<String>> rows) {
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
		if (!VIEW.equals(view) || snapshot(tenant, binding) == null) throw SalesScope.denied();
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
		var parsed = parse(engine, filename, input, sheet);
		String key = PREFIX + UUID.randomUUID().toString().replace("-", "");
		try (var conn = DriverManager.getConnection(url(key), "sa", "")) {
			write(conn, parsed, actor.tenant(), region, channel);
		} catch (SQLException e) {
			discard(key);
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
		return new Staged(key, parsed.snapshot());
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
		if (engine == null || !engine.file() || filename == null || sheet < 1) throw SalesPlan.invalid();
		String lower = filename.toLowerCase(Locale.ROOT);
		try {
			byte[] bytes = input.readNBytes(MAX_BYTES + 1);
			if (bytes.length == 0 || bytes.length > MAX_BYTES) throw SalesPlan.invalid();
			if (engine == Engine.CSV && lower.endsWith(".csv") && sheet == 1) return csv(bytes);
			if (engine == Engine.EXCEL && lower.endsWith(".xlsx")) {
				verifyExpansion(bytes);
				return excel(bytes, sheet);
			}
			throw SalesPlan.invalid();
		} catch (IOException | IllegalArgumentException | UncheckedIOException | org.apache.poi.ooxml.POIXMLException e) {
			throw SalesPlan.invalid();
		}
	}

	private static Parsed csv(byte[] bytes) throws IOException {
		var utf8 = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
		int offset = bytes.length >= 3 && bytes[0] == (byte) 0xef && bytes[1] == (byte) 0xbb && bytes[2] == (byte) 0xbf ? 3 : 0;
		try (var parser = CSVFormat.RFC4180.parse(new InputStreamReader(new ByteArrayInputStream(bytes, offset, bytes.length - offset), utf8))) {
			var iter = parser.iterator();
			if (!iter.hasNext()) throw SalesPlan.invalid();
			var headers = iter.next().toList();
			validateHeaders(headers);
			var rows = new ArrayList<List<String>>();
			while (iter.hasNext()) addRow(rows, iter.next().toList(), headers.size());
			return parsed(Engine.CSV, null, headers, rows);
		}
	}

	private static void verifyExpansion(byte[] bytes) throws IOException {
		try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
			byte[] buffer = new byte[8192];
			int entries = 0, total = 0;
			while (zip.getNextEntry() != null) {
				if (++entries > 128) throw SalesPlan.invalid();
				for (int n; (n = zip.read(buffer)) != -1;) {
					total += n;
					if (total > 16 * 1024 * 1024) throw SalesPlan.invalid();
				}
			}
			if (entries == 0) throw SalesPlan.invalid();
		}
	}

	private static Parsed excel(byte[] bytes, int sheetNumber) throws IOException {
		try (var book = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
			if (sheetNumber > book.getNumberOfSheets()) throw SalesPlan.invalid();
			var sheet = book.getSheetAt(sheetNumber - 1);
			var first = sheet.getRow(0);
			if (first == null || first.getLastCellNum() > MAX_COLUMNS || sheet.getLastRowNum() > MAX_ROWS) throw SalesPlan.invalid();
			var headers = new ArrayList<String>();
			for (int i = 0; i < first.getLastCellNum(); i++) {
				var cell = first.getCell(i, MissingCellPolicy.RETURN_BLANK_AS_NULL);
				if (cell == null || cell.getCellType() != CellType.STRING) throw SalesPlan.invalid();
				headers.add(cell.getStringCellValue().strip());
			}
			validateHeaders(headers);
			var rows = new ArrayList<List<String>>();
			for (int row = 1; row <= sheet.getLastRowNum(); row++) {
				var record = sheet.getRow(row);
				if (record == null) continue;
				if (record.getLastCellNum() > headers.size()) throw SalesPlan.invalid();
				var values = new ArrayList<String>();
				for (int i = 0; i < headers.size(); i++) {
					var cell = record.getCell(i, MissingCellPolicy.RETURN_BLANK_AS_NULL);
					values.add(cell == null ? "" : switch (cell.getCellType()) {
						case STRING -> cell.getStringCellValue();
						case NUMERIC -> DateUtil.isCellDateFormatted(cell) ? excelDate(cell.getLocalDateTimeCellValue())
							: BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros().toPlainString();
						case BOOLEAN -> Boolean.toString(cell.getBooleanCellValue());
						default -> throw SalesPlan.invalid();
					});
				}
				addRow(rows, values, headers.size());
			}
			return parsed(Engine.EXCEL, sheet.getSheetName(), headers, rows);
		}
	}

	private static void validateHeaders(List<String> headers) {
		var keys = new HashSet<String>();
		if (headers.isEmpty() || headers.size() > MAX_COLUMNS) throw SalesPlan.invalid();
		for (String value : headers) {
			if (!Datasets.label(value) || value.chars().anyMatch(Character::isISOControl)
				|| !keys.add(value.toLowerCase(Locale.ROOT)) || List.of("tenant_id", "region", "channel", "batch_id", "区域", "渠道").contains(value.toLowerCase(Locale.ROOT)))
				throw SalesPlan.invalid();
		}
	}

	private static void addRow(List<List<String>> rows, List<String> values, int width) {
		if (values.stream().allMatch(String::isBlank)) return;
		if (values.size() != width || rows.size() == MAX_ROWS || values.stream().anyMatch(v -> v.length() > MAX_VALUE || v.indexOf(0) >= 0))
			throw SalesPlan.invalid();
		rows.add(values.stream().map(String::strip).toList());
	}

	private static Parsed parsed(Engine engine, String sheet, List<String> headers, List<List<String>> rows) {
		if (rows.isEmpty()) throw SalesPlan.invalid();
		var columns = new ArrayList<Column>();
		for (int i = 0; i < headers.size(); i++) {
			int index = i;
			var values = rows.stream().map(r -> r.get(index)).filter(v -> !v.isEmpty()).toList();
			Kind kind = values.isEmpty() ? Kind.TEXT : values.stream().allMatch(FileSources::numeric) ? Kind.NUMBER
				: values.stream().allMatch(FileSources::isoDate) ? Kind.DATE : Kind.TEXT;
			columns.add(new Column("col_" + (i + 1), headers.get(i), kind));
		}
		return new Parsed(new Snapshot(engine, sheet, rows.size(), List.copyOf(columns)), rows);
	}

	private static boolean numeric(String s) {
		return s.matches("[+-]?(?:0|[1-9][0-9]{0,27})(?:\\.[0-9]{1,10})?");
	}

	private static String excelDate(java.time.LocalDateTime date) {
		return date.toLocalTime().equals(java.time.LocalTime.MIDNIGHT) ? date.toLocalDate().toString() : date.toString();
	}

	private static boolean isoDate(String s) {
		if (!s.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return false;
		try {
			return LocalDate.parse(s).getYear() > 0;
		} catch (DateTimeParseException e) {
			return false;
		}
	}
}
