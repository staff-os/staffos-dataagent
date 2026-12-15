package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Preparation.Op;
import io.staffos.dataagent.Preparation.Step;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;

class PreparationTest {
	private Object apply(Op op, Object value) {
		return Preparation.apply(new Step("f", op,null,null,null), value);
	}

	@Test
	void conversionIsStrictAndDoesNotReinterpretEmptyAsZero() {
		assertThat(apply(Op.TO_DATE," 2024-02-29 ")).isEqualTo(LocalDate.of(2024,2,29));
		assertThat(apply(Op.TO_NUMBER,"-23.40")).isEqualTo(new BigDecimal("-23.40"));
		assertThat(apply(Op.TO_NUMBER,null)).isNull();
		assertThatThrownBy(() -> apply(Op.TO_DATE,"2026-02-29")).isInstanceOf(RefreshPolicy.Rejected.class);
		for (var v : List.of("","NaN","1e10","2,400","12.1234567891234"))
			assertThatThrownBy(() -> apply(Op.TO_NUMBER,v)).isInstanceOf(RefreshPolicy.Rejected.class);
	}

	@Test
	void transformationsAreLiteralAndNullAware() {
		assertThat(Preparation.apply(new Step("f",Op.REPLACE,".*","",null)," .*05 ")).isEqualTo(" 05 ");
		assertThat(Preparation.apply(new Step("f",Op.ROUND,"2",null,null),-1.235)).isEqualTo(new BigDecimal("-1.24"));
		assertThat(Preparation.apply(new Step("f",Op.FILL,"无",null,null)," ")).isEqualTo("无");
		assertThat(apply(Op.EMPTY_NULL,"  ")).isNull();
		assertThat(Preparation.discarded(apply(Op.REQUIRE," "))).isTrue();
	}

	@Test
	void conversionMustMatchInputAndHiddenKeysStayInternal() {
		var steps = List.of(new Step("amount",Op.TO_NUMBER,null,null,"text"));
		var plan = new Preparation.Spec(List.of(),steps,List.of("sku"),"amount",null);
		var fields = List.of(new Field("sku","订单",Role.ID,"text"),new Field("amount","金额",Role.MEASURE,"DECIMAL"));
		var definition = new Definition("记录","src","orders_v",fields,"一行一单",null,Map.of(),plan);
		Preparation.validate(definition);
		assertThat(Preparation.raw(definition).fields().get(1).type()).isEqualTo("text");
		var projection = definition.withFields(List.of(fields.get(1)));
		assertThat(projection.preparation().original()).isEqualTo(definition);
		assertThat(projection.catalog().preparation()).isNull();
		assertThat(projection.catalog().fields()).containsExactly(fields.get(1));
		assertThatThrownBy(() -> Preparation.validate(new Definition("记录","src","orders_v",fields,"一行一单",null,Map.of(),
			new Preparation.Spec(List.of(),steps,List.of("tenant_id"),null,null)))).isInstanceOf(ResponseStatusException.class);
	}
}
