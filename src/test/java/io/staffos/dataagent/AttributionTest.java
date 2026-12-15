package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Attribution.Periods;
import io.staffos.dataagent.Semantics.Op;

class AttributionTest {
	private static Periods pair(long before, long after) {
		return new Periods(BigDecimal.valueOf(before), BigDecimal.valueOf(after));
	}

	@Test
	void symmetricSplitAndRefundSign() {
		var effects = Attribution.split("收款", pair(100, 240), pair(10, 12), false);
		assertThat(effects.get(0).amount()).isEqualByComparingTo("30");
		assertThat(effects.get(1).amount()).isEqualByComparingTo("110");
		var deduct = Attribution.split("退款", pair(100, 240), pair(10, 12), true);
		assertThat(deduct.get(0).amount()).isEqualByComparingTo("-30");
		assertThat(deduct.get(1).amount()).isEqualByComparingTo("-110");
	}

	@Test
	void missingUnitPriceIsNotZero() {
		assertThat(Attribution.split("收款", pair(0, 25), pair(0, 2), false))
			.containsExactly(new Attribution.Effect("收款新增", BigDecimal.valueOf(25)));
		assertThat(Attribution.split("退款", pair(10, 0), pair(1, 0), true))
			.containsExactly(new Attribution.Effect("退款退出", BigDecimal.TEN));
		assertThatThrownBy(() -> Attribution.split("收款", pair(10, 20), pair(0, 1), false))
			.isInstanceOf(ResponseStatusException.class);
	}

	@Test
	void ratioUsesGlobalDenominators() {
		var effects = Attribution.ratio(Op.PERCENT, pair(10, 30), pair(100, 200), pair(10, 30), pair(100, 200));
		assertThat(effects.get(0).amount()).isEqualByComparingTo("15");
		assertThat(effects.get(1).amount()).isEqualByComparingTo("-10");
		assertThatThrownBy(() -> Attribution.ratio(Op.DIVIDE, pair(0, 10), pair(0, 5), pair(0, 10), pair(0, 5)))
			.isInstanceOf(ResponseStatusException.class);
	}
}
