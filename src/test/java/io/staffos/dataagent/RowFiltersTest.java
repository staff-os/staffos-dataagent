package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.RowFilters.Group;
import io.staffos.dataagent.RowFilters.Mode;
import io.staffos.dataagent.RowFilters.Op;
import io.staffos.dataagent.RowFilters.Rule;
import io.staffos.dataagent.RowFilters.Term;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;

class RowFiltersTest {
	private final List<Field> fields = List.of(new Field("amount", "实收", Role.MEASURE, "DECIMAL"),
		new Field("code", "编号", Role.DIMENSION, "text"), new Field("day", "日期", Role.TIME, "DATE"));
	private final List<String> order = List.of("day", "amount", "code");
	private RowFilters compile(Mode mode, Group... groups) {
		return RowFilters.compile(new Rule(mode, List.of(groups)), fields, order);
	}

	@Test
	void nullAndListHaveExplicitSemantics() {
		var include = new Term("code", Op.IN, List.of("A","B"));
		var exclude = new Term("amount", Op.NOT_IN, List.of("5.0"));
		var missing = new Term("amount", Op.IS_NULL, List.of());
		var filter = compile(Mode.ALL, new Group(Mode.ALL, List.of(include)), new Group(Mode.ANY, List.of(exclude, missing)));
		assertThat(filter.keep(new Object[]{null, new BigDecimal("5.000"), "A"})).isFalse();
		assertThat(filter.keep(new Object[]{null, null, "B"})).isTrue();
		assertThat(filter.keep(new Object[]{null, 7, "a"})).isFalse();
		assertThat(filter.keep(new Object[]{null, null, null})).isFalse();
		assertThat(filter.hits()).containsExactly(2L, 3L);
		assertThat(filter.rejected()).isEqualTo(3L);
		assertThat(compile(Mode.ALL, new Group(Mode.ALL, List.of(exclude))).keep(new Object[]{null, null, "A"})).isFalse();
	}

	@Test
	void inclusiveDatesAndPlainText() {
		var dates = new Term("day", Op.BETWEEN, List.of("2024-02-29", "2024-03-01"));
		var literal = new Term("code", Op.CONTAINS, List.of("%_'"));
		var filter = compile(Mode.ANY, new Group(Mode.ALL, List.of(dates)), new Group(Mode.ALL, List.of(literal)));
		assertThat(filter.keep(new Object[]{java.sql.Date.valueOf("2024-02-29"), null, "abc"})).isTrue();
		assertThat(filter.keep(new Object[]{java.time.LocalDate.parse("2024-03-01"), null, null})).isTrue();
		assertThat(filter.keep(new Object[]{java.sql.Date.valueOf("2024-03-02"), null, "abc"})).isFalse();
		assertThat(filter.keep(new Object[]{null, null, "sku%_'ABC"})).isTrue();
	}

	@Test
	void invalidBoundsAndIdentifiersFailBeforeExecution() {
		for (Term term : List.of(new Term("day", Op.LE, List.of("2026-02-29")),
				new Term("amount", Op.BETWEEN, List.of("100", "98")),
				new Term("code", Op.IN, java.util.Collections.nCopies(21, "A")),
				new Term("region", Op.NOT_NULL, List.of()),
				new Term("amount", Op.EQ, List.of("1e999999")),
				new Term("code", Op.GT, List.of("A")))) {
			assertThatThrownBy(() -> compile(Mode.ALL, new Group(Mode.ANY, List.of(term))))
				.isInstanceOf(ResponseStatusException.class);
		}
	}
}
