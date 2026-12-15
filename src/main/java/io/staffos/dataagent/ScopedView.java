package io.staffos.dataagent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;
import io.staffos.dataagent.Warehouse.Table;

// 预览与质量检查共用同一个已授权投影。只允许服务端目录中的字段进入查询。
record ScopedView(Table table, List<Field> fields, String statement, Map<String, Object> parameters) {
	private static final int SAMPLE_LIMIT = 10000;

	record Stats(Field field, long missing, long distinctValues, String low, String high) {
	}

	record Profile(int version, long rows, int limit, List<Stats> columns, java.time.Instant checkedAt) {
	}

	static String scope(String prefix) {
		return prefix + "tenant_id=:tenant AND " + prefix + "region IN (:regions) AND " + prefix + "channel IN (:channels)";
	}

	static Map<String, Object> parameters(StaffAccess.Actor actor) {
		return Map.of("tenant", actor.tenant(), "regions", actor.scope().regions(), "channels", actor.scope().channels());
	}

	// 临时库可能把整数和金额返回为科学计数法。文本编号保留原样。
	static String display(Field field, String value) {
		if (value == null || value.length() > 200 || !Federation.family(field.type()).equals("number")
				|| !value.matches("[+-]?[0-9]+(?:[.][0-9]+)?[Ee][+-]?[0-9]{1,3}")) return value;
		return new java.math.BigDecimal(value).toPlainString();
	}

	Profile profile(int version) {
		List<String> aggregates = new ArrayList<>();
		aggregates.add("COUNT(*)");
		for (var field : fields) {
			String quoted = table.quote(field.key());
			boolean range = field.role() == Role.MEASURE || field.role() == Role.TIME;
			aggregates.add("COUNT(" + quoted + ")");
			aggregates.add("COUNT(DISTINCT " + quoted + ")");
			aggregates.add(range ? "MIN(" + quoted + ")" : "NULL");
			aggregates.add(range ? "MAX(" + quoted + ")" : "NULL");
		}
		// 限制参与聚合的行数，区分样本与全量，不把底表原始记录发送给浏览器。
		String sql = "SELECT " + String.join(",", aggregates) + " FROM (" + statement + " LIMIT " + SAMPLE_LIMIT + ") sample_rows";
		return table.jdbc().queryForObject(sql, parameters, (rs, index) -> {
			long rows = rs.getLong(1);
			List<Stats> columns = new ArrayList<>();
			int at = 2;
			for (var f : fields) {
				columns.add(new Stats(f, rows - rs.getLong(at++), rs.getLong(at++), display(f, rs.getString(at++)), display(f, rs.getString(at++))));
			}
			return new Profile(version, rows, SAMPLE_LIMIT, columns, java.time.Instant.now());
		});
	}
}
