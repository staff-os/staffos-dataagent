package io.staffos.dataagent;

import java.util.HashSet;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Role;
import io.staffos.dataagent.Warehouse.Table;

// 每份规则只适用于当前用户、模型版本、字段、行范围和上游修订构成的物化分区。
record RefreshPolicy(int minutes, String dateField, int days, int minRows, List<String> required, String uniqueField) {
	static final RefreshPolicy DEFAULT = new RefreshPolicy(0, null, 1, 0, List.of(), null);
	static final int MAX_ROWS = 1_000_000;

	void validate(Actor actor, Definition model) {
		if (!List.of(0, 5, 15, 30).contains(minutes) || days < 1 || days > 31 || minRows < 0 || minRows > MAX_ROWS
			|| required == null || required.size() > 16 || new HashSet<>(required).size() != required.size()) throw SalesPlan.invalid();
		if (minRows > 0 || !required.isEmpty() || uniqueField != null) actor.require("data:profile");
		var allowed = new HashSet<String>();
		for (var field : model.fields()) allowed.add(field.key());
		if (!allowed.containsAll(required) || uniqueField != null && !allowed.contains(uniqueField)) throw SalesPlan.invalid();
		if (dateField == null) return;
		if (model.preparation() != null && !model.preparation().keys().isEmpty() && !model.preparation().keys().contains(dateField))
			throw SalesPlan.invalid();
		if (model.relatedFields().containsKey(dateField)
			|| model.join() != null && model.join().extra().stream().anyMatch(a -> a.outputs().containsKey(dateField))
			|| model.fields().stream().noneMatch(f -> f.key().equals(dateField) && f.role() == Role.TIME && "DATE".equalsIgnoreCase(f.type())))
			throw SalesPlan.invalid();
	}

	static final class Rejected extends ResponseStatusException {
		final String detail;
		Rejected(String detail) {
			super(HttpStatus.UNPROCESSABLE_ENTITY);
			this.detail = detail;
		}
	}

	// 在切换快照前检查完整候选数据，而非模型页上的抽样数据。
	long verify(JdbcTemplate db, Table table) {
		long rows = db.queryForObject("SELECT COUNT(*) FROM fact_snapshot", Long.class);
		if (rows > MAX_ROWS) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
		if (rows < minRows) throw new Rejected("行数 " + rows + " 低于下限 " + minRows);
		if (!required.isEmpty()) {
			String columns = required.stream().map(k -> "COUNT(" + table.quote(k) + ")").collect(java.util.stream.Collectors.joining(","));
			db.query("SELECT " + columns + " FROM fact_snapshot", rs -> {
				for (int i = 0; i < required.size(); i++) {
					long missing = rows - rs.getLong(i + 1);
					if (missing != 0) throw new Rejected(required.get(i) + " 有 " + missing + " 个空值");
				}
			});
		}
		if (uniqueField != null) {
			long distinct = db.queryForObject("SELECT COUNT(DISTINCT " + table.quote(uniqueField) + ") FROM fact_snapshot", Long.class);
			if (distinct != rows) throw new Rejected(uniqueField + " 有 " + (rows - distinct) + " 行重复或为空");
		}
		return rows;
	}
}
