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

// 每次读数独占一个无名内存库。只复制两侧当前可见的行、匹配键与投影列，关闭连接即销毁。
final class Federation {
	private static final int MAX_ROWS = 10000;
	private static final Semaphore SLOTS = new Semaphore(3);

	static String family(String type) {
		return switch (type.toUpperCase(Locale.ROOT)) {
			case "VARCHAR", "CHARACTER VARYING", "TEXT", "NVARCHAR", "STRING", "VARCHAR2" -> "text";
			case "NUMERIC", "DECIMAL", "INT", "INTEGER", "INT2", "INT4", "INT8", "BIGINT", "TINYINT", "SMALLINT" -> "number";
			case "DATE" -> "date";
			default -> "";
		};
	}

	static <T> T run(ModelJoin source, Map<String, Object> params, Function<ModelJoin,T> read) {
		if (!SLOTS.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "跨源任务繁忙，请稍后重试");
		try (var conn = DriverManager.getConnection("jdbc:h2:mem:;DATABASE_TO_LOWER=TRUE;TRACE_LEVEL_FILE=0")) {
			var jdbc = new JdbcTemplate(new SingleConnectionDataSource(conn, true));
			jdbc.setQueryTimeout(15);
			var d = source.definition();
			var left = new LinkedHashSet<>(List.of("tenant_id", "region", "channel", d.join().leftKey()));
			var right = new LinkedHashSet<>(List.of("tenant_id", "region", "channel", d.join().rightKey()));
			for (var field : d.fields()) {
				var from = d.relatedFields().get(field.key());
				if (from == null) left.add(field.key());
				else right.add(from);
			}
			var budget = new Budget();
			var main = budget.copy(jdbc, "model_main", source.main(), left, params);
			var related = budget.copy(jdbc, "model_related", source.related(), right, params);
			var local = new ModelJoin(main, related, d);
			local.requireUnique(params, true);
			return read.apply(local);
		} catch (SQLException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "跨源计算资源不可用");
		} finally {
			SLOTS.release();
		}
	}

	private static final class Budget {
		private int remaining = 8 * 1024 * 1024;

		Table copy(JdbcTemplate jdbc, String name, Table source, Set<String> keys, Map<String, Object> params) {
			String fields = keys.stream().map(source::quote).collect(Collectors.joining(","));
			String sql = "SELECT " + fields + " FROM " + source.name() + " WHERE " + ScopedView.scope("") + " LIMIT " + (MAX_ROWS + 1);
			// 目标表采用双引号标识符，避免保留字和大小写歧义。列类型从驱动元数据映射到固定白名单。
			var target = new Table(new NamedParameterJdbcTemplate(jdbc), name, Engine.POSTGRESQL);
			source.jdbc().execute(sql, params, statement -> {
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
						}
					}
					if (!batch.isEmpty()) jdbc.batchUpdate(insert, batch);
					return null;
				}
			});
			return target;
		}
	}

	private static String type(ResultSetMetaData md, int i) throws SQLException {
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
