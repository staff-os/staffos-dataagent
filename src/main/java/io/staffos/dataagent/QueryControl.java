
package io.staffos.dataagent;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.RowMapperResultSetExtractor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

// 当前线程只绑定本次任务的语句，中止时同时通知 JDBC 驱动。
final class QueryControl {
	static final ThreadLocal<QueryControl> ACTIVE = new ThreadLocal<>();
	private volatile PreparedStatement active;
	private volatile boolean cancelled;

	static void checkpoint() {
		var control = ACTIVE.get();
		if (control != null && control.cancelled) throw new CancellationException();
	}

	boolean cancelled() {
		return cancelled;
	}

	void cancel() {
		cancelled = true;
		var stmt = active;
		if (stmt != null) {
			try {
				stmt.cancel();
			} catch (SQLException ignored) {
				// 驱动可能已在另一线程关闭语句，取消后仍丢弃查询结果。
			}
		}
	}

	static <T> List<T> fetch(NamedParameterJdbcTemplate jdbc, String sql, Map<String, Object> params, RowMapper<T> mapper) {
		return execute(jdbc, sql, params, statement -> {
			try (var rs = statement.executeQuery()) {
				return new RowMapperResultSetExtractor<>(mapper).extractData(rs);
			}
		});
	}

	// 流式跨源搬运也受当前查询中止控制，首行返回前即可通知驱动。
	static <T> T execute(NamedParameterJdbcTemplate jdbc, String sql, Map<String, Object> params,
			org.springframework.jdbc.core.PreparedStatementCallback<T> action) {
		QueryControl control = ACTIVE.get();
		if (control == null) return jdbc.execute(sql,params,action);
		return jdbc.execute(sql,params,statement -> {
			control.active = statement;
			try {
				checkpoint();
				var result = action.doInPreparedStatement(statement);
				checkpoint();
				return result;
			} finally {
				control.active = null;
			}
		});
	}
}
