package io.staffos.dataagent;

import java.sql.DriverManager;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Warehouse.Engine;
import io.staffos.dataagent.Warehouse.Table;

// 每次读数独占一个临时磁盘库。只复制两侧当前可见的行、匹配键与投影列，关闭连接即销毁。
final class Federation {
	private static final int MAX_ROWS = 1000000;
	private static final Semaphore SLOTS = new Semaphore(2);

	static String family(String type) {
		return switch (type.toUpperCase(Locale.ROOT)) {
			case "VARCHAR", "CHARACTER VARYING", "TEXT", "NVARCHAR", "STRING", "VARCHAR2" -> "text";
			case "NUMERIC", "DECIMAL", "INT", "INTEGER", "INT2", "INT4", "INT8", "BIGINT", "TINYINT", "SMALLINT",
				"INT16", "INT32", "INT64", "UINT8", "UINT16", "UINT32", "UINT64" -> "number";
			case "DATE" -> "date";
			default -> "";
		};
	}

	record Joined(Table table, java.util.function.Supplier<ModelJoin.Summary> summary) {
	}

	static <T> T run(ModelJoin source, Map<String, Object> params, Function<Joined,T> read) {
		return run(source, params, null, read);
	}

	static <T> T run(ModelJoin source, Map<String, Object> params, Materializations.Window window, Function<Joined,T> read) {
		return temporary(SLOTS, jdbc -> read.apply(assemble(source, jdbc, params, window, null, null)));
	}

	static <T> T optimized(ModelJoin source, Map<String, Object> params, ScanPlan main, List<ScanPlan.Stage> stages, Function<Joined,T> read) {
		return temporary(SLOTS, jdbc -> read.apply(assemble(source, jdbc, params, null, main, stages)));
	}

	static <T> T temporary(Semaphore slots, Function<JdbcTemplate,T> action) {
		if (!slots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "跨源任务繁忙，请稍后重试");
		java.nio.file.Path path = null;
		try {
			path = java.nio.file.Files.createTempDirectory("analytics-join-");
			try (var conn = DriverManager.getConnection("jdbc:h2:file:" + path.resolve("work")
				+ ";DATABASE_TO_LOWER=TRUE;TRACE_LEVEL_FILE=0;CACHE_SIZE=8192;MAX_MEMORY_ROWS=4096")) {
				var jdbc = new JdbcTemplate(new SingleConnectionDataSource(conn, true));
				jdbc.setQueryTimeout(40);
				conn.setAutoCommit(false);
				return action.apply(jdbc);
			}
		} catch (SQLException | java.io.IOException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "跨源计算资源不可用");
		} finally {
			slots.release();
			if (path != null) org.springframework.util.FileSystemUtils.deleteRecursively(path.toFile());
		}
	}

	private record DimensionKey(Table table, List<String> matching) {}
	private record Dimension(DimensionKey key, Set<String> columns, List<Integer> roles) {}

	// 一张维表可能同时扮演多个角色。相同会话、视图和匹配键才共用一份临时数据。
	// 输出字段取并集，保留所有级联键。匹配键不同会改变空键过滤和唯一性检查，必须独立读取。
	private static List<Table> dimensions(ModelJoin source, List<ModelJoin.Arm> arms, JdbcTemplate jdbc,
			Map<String,Object> params, Budget budget, List<ScanPlan.Stage> stages) {
		var groups = new java.util.LinkedHashMap<DimensionKey,Dimension>();
		var tables = new Table[arms.size()];
		for (int i=0; i<arms.size(); i++) {
			var arm = arms.get(i);
			var key = new DimensionKey(source.side(i),arm.pairs().stream().map(ModelJoin.Pair::rightKey).toList());
			var group = groups.computeIfAbsent(key,k->new Dimension(k,new LinkedHashSet<>(k.matching()),new ArrayList<>()));
			group.roles().add(i);
			group.columns().addAll(arm.outputs().values());
			for (var child : arms)
				if (child.origin()==i+1) child.pairs().forEach(pair->group.columns().add(pair.leftKey()));
		}
		for (var group : groups.values()) {
			var key = group.key();
			String name = "dim"+group.roles().get(0);
			var table = budget.transfer(jdbc,name,key.table(),group.columns(),params,null,null,key.matching(),stages,group.roles().size());
			var right = key.matching().stream().map(table::quote).toList();
			try {
				jdbc.execute("CREATE UNIQUE INDEX idx_" + name + " ON " + name + "(" + String.join(",",right) + ")");
			} catch (org.springframework.dao.DuplicateKeyException e) {
				throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "维表匹配键不唯一");
			}
			group.roles().forEach(role->tables[role]=table);
		}
		return List.of(tables);
	}

	private static Joined assemble(ModelJoin source, JdbcTemplate jdbc, Map<String,Object> params, Materializations.Window window,
			ScanPlan scan, List<ScanPlan.Stage> stages) {
		var budget = new Budget();
		var arms = source.arms();
		var dimensions = dimensions(source,arms,jdbc,params,budget,stages);
		var keys = new LinkedHashSet<>(List.of("tenant_id", "region", "channel"));
		var projections = new ArrayList<>(List.of("m.tenant_id", "m.region", "m.channel"));
		var links = new StringBuilder(" FROM model_main m");
		var matched = new ArrayList<String>();
		var mandatory = new ArrayList<String>();
		var missing = new ArrayList<String>();
		var aliases = new java.util.HashSet<String>();
		for (int i = 0; i < arms.size(); i++) {
			var arm = arms.get(i);
			var pairs = arm.pairs();
			if (arm.origin() == 0) pairs.forEach(pair -> keys.add(pair.leftKey()));
			var name = "dim" + i;
			var dimension = dimensions.get(i);
			var right = pairs.stream().map(pair -> dimension.quote(pair.rightKey())).toList();
			String origin = arm.origin() == 0 ? "m" : "dim" + (arm.origin() - 1);
			var clauses = new ArrayList<String>();
			for (var pair : pairs) {
				String left = origin + "." + dimension.quote(pair.leftKey());
				missing.add(left + " IS NULL");
				clauses.add(left + "=" + name + "." + dimension.quote(pair.rightKey()));
			}
			String match = name + "." + right.get(0) + " IS NOT NULL";
			matched.add(match);
			if (arm.kind() == ModelJoin.Kind.INNER) mandatory.add(match);
			links.append(" LEFT JOIN ").append(dimension.name()).append(" ").append(name).append(" ON ").append(String.join(" AND ",clauses));
			arm.outputs().forEach((alias, physical) -> {
				aliases.add(alias);
				projections.add(name + "." + dimension.quote(physical) + " AS " + dimension.quote(alias));
			});
		}
		for (var f : source.definition().fields()) {
			if (aliases.contains(f.key()) || List.of("region", "channel").contains(f.key())) continue;
			keys.add(f.key());
			projections.add("m." + Engine.POSTGRESQL.quote(f.key()));
		}
		var main = budget.transfer(jdbc, "model_main", source.main(), keys, params, window, scan, List.of(), stages, 1);
		var filter = mandatory.isEmpty() ? "" : " WHERE " + String.join(" AND ", mandatory);
		var plan = "(SELECT " + String.join(",", projections) + links + filter + ") model_rows";
		return new Joined(new Table(main.jdbc(), plan, main.engine()), () -> {
			var summary = "SELECT COUNT(*), COUNT(CASE WHEN " + String.join(" OR ", missing)
				+ " THEN 1 END), COUNT(CASE WHEN " + String.join(" AND ", matched)
				+ " THEN 1 END), COUNT(CASE WHEN " + (mandatory.isEmpty() ? "TRUE" : String.join(" AND ", mandatory))
				+ " THEN 1 END)" + links;
			return jdbc.queryForObject(summary, (rs, i) -> new ModelJoin.Summary(rs.getLong(1), rs.getLong(2),
				rs.getLong(1) - rs.getLong(3), rs.getLong(4)));
		});
	}

	static final class Budget {
		private long remaining = 512L * 1024 * 1024;

		Table copy(JdbcTemplate jdbc, String name, Table source, Set<String> keys, Map<String, Object> params) {
			return copy(jdbc, name, source, keys, params, null);
		}

		Table copy(JdbcTemplate jdbc, String name, Table source, Set<String> keys, Map<String,Object> params, Materializations.Window window) {
			return transfer(jdbc, name, source, keys, params, window, null, List.of(), null, 1);
		}

		private Table transfer(JdbcTemplate jdbc, String name, Table source, Set<String> keys, Map<String,Object> params,
				Materializations.Window window, ScanPlan scan, List<String> joinKeys, List<ScanPlan.Stage> stages, int roles) {
			long start = System.nanoTime();
			long previous = remaining;
			QueryControl.checkpoint();
			String constraint = "";
			if (window != null) {
				String column = source.quote(window.field());
				constraint = " AND (" + column + " >= :refreshStart OR " + column + " IS NULL)";
				params = new java.util.HashMap<>(params);
				params.put("refreshStart", java.sql.Date.valueOf(window.from()));
			}
			if (scan != null) {
				params = new java.util.HashMap<>(params);
				constraint += scan.bind(source,params);
			}
			// 右侧任一匹配键为空的记录不可能参与等值匹配，保留其他行的完整唯一性校验。
			for (String key : joinKeys) constraint += " AND " + source.quote(key) + " IS NOT NULL";
			String fields = keys.stream().map(source::quote).collect(Collectors.joining(","));
			String sql = "SELECT " + fields + " FROM " + source.name() + " WHERE " + ScopedView.scope("") + constraint + " LIMIT " + (MAX_ROWS + 1);
			// 目标表采用双引号标识符，避免保留字和大小写歧义。列类型从驱动元数据映射到固定白名单。
			var target = new Table(new NamedParameterJdbcTemplate(jdbc), name, Engine.POSTGRESQL);
			int countRows = QueryControl.execute(source.jdbc(),sql,params,statement -> {
				if (source.engine() == Engine.POSTGRESQL || source.engine() == Engine.MYSQL) {
					statement.getConnection().setAutoCommit(false);
					statement.setFetchSize(source.engine() == Engine.MYSQL ? Integer.MIN_VALUE : 1000);
				}
				try (var rs = statement.executeQuery()) {
					var md = rs.getMetaData();
					var definitions = new ArrayList<String>();
					for (String key : keys) definitions.add(target.quote(key) + " " + type(md, definitions.size() + 1));
					jdbc.execute("CREATE TABLE " + name + " (" + String.join(",", definitions) + ")");
					String insert = "INSERT INTO " + name + " VALUES (" + String.join(",", java.util.Collections.nCopies(keys.size(), "?")) + ")";
					var batch = new ArrayList<Object[]>();
					int count = 0;
					while (rs.next()) {
						if (++count > MAX_ROWS) throw limit();
						if (count % 500 == 0) QueryControl.checkpoint();
						Object[] row = new Object[keys.size()];
						for (int i = 0; i < row.length; i++) {
							var value = rs.getObject(i + 1);
							remaining -= value instanceof String s ? 24 + 2 * s.length() : 48;
							if (remaining < 0) throw limit();
							row[i] = value;
						}
						batch.add(row);
						if (batch.size() == 250) {
							jdbc.batchUpdate(insert, batch);
							batch.clear();
							if (count % 5000 == 0) jdbc.execute("COMMIT");
						}
					}
					if (!batch.isEmpty()) jdbc.batchUpdate(insert, batch);
					jdbc.execute("COMMIT");
					return count;
				}
			});
			if (stages!=null) stages.add(new ScanPlan.Stage(name,countRows,keys.size(),previous-remaining,(System.nanoTime()-start)/1000000, roles));
			return target;
		}
	}

	static String type(ResultSetMetaData md, int i) throws SQLException {
		return switch (md.getColumnType(i)) {
			case Types.VARCHAR, Types.NVARCHAR, Types.LONGVARCHAR, Types.CHAR -> "VARCHAR";
			case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> "NUMERIC(38)";
			case Types.DECIMAL, Types.NUMERIC -> "DECFLOAT(100000)";
			case Types.REAL, Types.DOUBLE, Types.FLOAT -> "DOUBLE PRECISION";
			case Types.DATE -> "DATE";
			case Types.TIMESTAMP -> "TIMESTAMP(9)";
			case Types.TIMESTAMP_WITH_TIMEZONE -> "TIMESTAMP(9) WITH TIME ZONE";
			default -> throw SalesPlan.invalid();
		};
	}

	private static ResponseStatusException limit() {
		return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "跨源输入超限，请缩小视图或改用数仓汇总");
	}
}
