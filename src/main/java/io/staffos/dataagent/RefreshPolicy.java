package io.staffos.dataagent;

import java.util.HashSet;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Role;

// 每份规则只适用于当前用户、模型版本、字段、行范围和上游修订构成的物化分区。
record RefreshPolicy(int minutes, String dateField, int days, int minRows, List<String> required, String uniqueField, QualityRules quality) {
	RefreshPolicy(int minutes, String dateField, int days, int minRows, List<String> required, String uniqueField) {
		this(minutes,dateField,days,minRows,required,uniqueField,null);
	}
	static final RefreshPolicy DEFAULT = new RefreshPolicy(0, null, 1, 0, List.of(), null);
	static final int MAX_ROWS = 1_000_000;

	void validate(Actor actor, Definition model) {
		if (!List.of(0, 5, 15, 30).contains(minutes) || days < 1 || days > 31 || minRows < 0 || minRows > MAX_ROWS
			|| required == null || required.size() > 16 || new HashSet<>(required).size() != required.size()) throw SalesPlan.invalid();
		if (minRows > 0 || !required.isEmpty() || uniqueField != null || quality!=null) actor.require("data:profile");
		if (quality!=null) quality.validate(model,this);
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
		final QualityReport report;
		Rejected(String detail) {
			super(HttpStatus.UNPROCESSABLE_ENTITY);
			this.detail = detail;
			this.report = null;
		}

		Rejected(QualityReport report) {
			super(HttpStatus.UNPROCESSABLE_ENTITY);
			this.detail = report.reason();
			this.report = report;
		}
	}
}
