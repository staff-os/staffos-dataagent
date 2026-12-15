package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Calculations.Formula;
import io.staffos.dataagent.Calculations.Op;
import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;

class CalculationsTest {
	private static final String GAIN = "calc_0123456789ab", RATE = "calc_0123456789ac", GROUP = "calc_0123456789ad";
	private final List<Field> raw = List.of(new Field("total", "实收", Role.MEASURE, "DECIMAL"),
		new Field("cost", "成本", Role.MEASURE, "BIGINT"), new Field("day", "日期", Role.TIME, "DATE"),
		new Field("code", "商品", Role.DIMENSION, "text"));
	private final Formula gain = binary(GAIN, "毛利", Op.SUBTRACT, "total", "cost", null);
	private final Formula rate = binary(RATE, "逐笔毛利率", Op.DIVIDE, GAIN, "total", null);

	private static Formula binary(String key, String name, Op op, String left, String right, String constant) {
		return new Formula(key, name, op, left, right, constant, null, null, null);
	}

	private Definition model(Formula... formulas) {
		var outputs = new ArrayList<>(raw);
		for (var f : formulas) outputs.add(f.output());
		var plan = new Preparation.Spec(List.of(), List.of(), List.of(), null, null, List.of(formulas), null);
		return new Definition("销售", "db", "orders", outputs, null, null, Map.of(), plan);
	}

	private Calculations plan(Formula... formulas) {
		var d = model(formulas);
		Datasets.checkDefinition(d);
		Preparation.validate(d);
		return Calculations.compile(d, d.fields().stream().map(Field::key).toList());
	}

	@Test
	void decimalsNullsAndZeroDenominators() {
		var calc = plan(gain, rate);
		assertThat(calc.physicalCount()).isEqualTo(4);
		var row = new Object[]{new BigDecimal("3.00"), 2L, null, null, null, null};
		var charged = new ArrayList<>();
		calc.apply(row, charged::add);
		assertThat(charged).containsExactly(BigDecimal.ONE, new BigDecimal("0.333333333333"));
		row[0] = 0;
		calc.apply(row, charged::add);
		assertThat(row[4]).isEqualTo(new BigDecimal("-2"));
		assertThat(row[5]).isNull();
		row[0] = null;
		calc.apply(row, charged::add);
		assertThat(row[4]).isNull();
		assertThat(row[5]).isNull();
		assertThat(calc.zeroDivisors()).containsExactly(0L, 1L);
	}

	@Test
	void numericPreviewExpandsOnlyTypedScientificNumbers() {
		assertThat(ScopedView.display(new Field("sku_id", "编号", Role.ID, "BIGINT"), "1E+1")).isEqualTo("10");
		assertThat(ScopedView.display(raw.get(0), "1.5E+4")).isEqualTo("15000");
		assertThat(ScopedView.display(raw.get(3), "1E+1")).isEqualTo("1E+1");
	}

	@Test
	void calendarCaseAndConcatenationAreOrdered() {
		var month = binary(GAIN, "月", Op.MONTH, "day", null, null);
		var joined = binary(RATE, "订货月", Op.CONCAT, GAIN, "code", " / ");
		var test = new RowFilters.Term(RATE, RowFilters.Op.STARTS, List.of("2024-02"));
		var rule = new RowFilters.Rule(RowFilters.Mode.ALL, List.of(new RowFilters.Group(RowFilters.Mode.ANY, List.of(test))));
		var category = new Formula(GROUP, "账期", Op.CASE, null, null, null, rule, "闰月订单", "其他");
		var calc = plan(month, joined, category);
		var row = new Object[]{null, 4L, Date.valueOf("2024-02-29"), "A", null, null, null};
		calc.apply(row, x -> {});
		assertThat(row[5]).isEqualTo("2024-02 / A");
		assertThat(row[6]).isEqualTo("闰月订单");
		row[2] = null;
		calc.apply(row, x -> {});
		assertThat(row[5]).isNull();
		assertThat(row[6]).isEqualTo("其他");
		assertThat(Calculations.lineage(model(month, joined, category)).get(GROUP)).isEqualTo(Set.of("day", "code"));
		assertThat(Preparation.raw(model(month, joined, category)).fields()).isEqualTo(raw);
	}

	@Test
	void invalidInputsScopeCyclesAndExcessivePrecisionFailClosed() {
		for (var wrong : List.of(rate, binary(GAIN, "金额", Op.ADD, "total", "region", null),
				binary(GAIN, "金额", Op.ADD, "total", "cost", "1"),
				binary(GAIN, "金额", Op.ADD, "total", null, "1e1000000"),
				binary(GAIN, "金额", Op.DIVIDE, "total", null, "-0.00"),
				binary(GAIN, "金额", Op.ADD, GAIN, null, "1"),
				binary(GAIN, "金额", Op.MONTH, "total", null, null),
				binary(GAIN, "金额", Op.CONCAT, "code", "channel", ""),
				binary(GAIN, "实收", Op.ADD, "total", null, "1"),
				binary("amount", "金额", Op.ADD, "total", null, "1"))) {
			assertThatThrownBy(() -> plan(wrong)).isInstanceOf(ResponseStatusException.class);
		}
		var calc = plan(binary(GAIN, "放大", Op.MULTIPLY, "total", null, "100"));
		assertThatThrownBy(() -> calc.apply(new Object[]{new BigDecimal("1e37"), 0, null, null, null}, x -> {}))
			.isInstanceOf(RefreshPolicy.Rejected.class);
	}

	@Test
	void changesPropagateWithoutChangingTheOutputKey() {
		var revised = binary(GAIN, "毛利", Op.SUBTRACT, "total", null, "5");
		var cols = ModelRevisions.columns(model(gain, rate), model(revised, rate), List.of());
		assertThat(cols.stream().filter(c -> c.change().equals("计算规则变化")).map(ModelRevisions.Column::key))
			.containsExactly(GAIN, RATE);
		assertThat(Calculations.lineage(model(gain, rate)).get(RATE)).isEqualTo(Set.of("cost", "total"));
	}
}
