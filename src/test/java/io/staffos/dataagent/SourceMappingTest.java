package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.ModelJoin.Arm;
import io.staffos.dataagent.ModelJoin.Kind;
import io.staffos.dataagent.ModelJoin.Pair;
import io.staffos.dataagent.ModelJoin.Relation;
import io.staffos.dataagent.SourceMapping.Part;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;

class SourceMappingTest {
	private Field field(String key) { return new Field(key, key, Role.DIMENSION, "text"); }
	private List<Field> fields(String... keys) { return java.util.Arrays.stream(keys).map(this::field).toList(); }

	private Definition sales() {
		var extra = new Arm("shops", "areas", "province", "province_id", Kind.LEFT,
			Map.of("dim_area","title"), List.of(), 1);
		var join = new Relation("shops","shop","id", Kind.LEFT, "shops", List.of(extra), List.of(new Pair("year","fiscal")));
		return new Definition("销售", "orders", "sales", fields("code", "related_name", "dim_area"),
			"订单", join, Map.of("related_name", "label"));
	}

	@Test
	void changingDimensionRemapsItsChildButKeepsOtherSourcesAndOutputAliases() {
		var old = sales();
		var previous = SourceMapping.parts(old).get(1);
		var next = new Part(SourceMapping.Kind.JOIN, 1, "new_shops", "buildings");
		var columns = fields("shop_id", "fiscal", "display", "territory");
		var plan = SourceMapping.outline(old, previous, next, fields("id", "fiscal", "label", "province"), columns, false);
		assertThat(plan.required()).hasSize(4);
		var mapped = new SourceMapping(old, plan, columns, Map.of("id", "shop_id", "fiscal", "fiscal",
			"province", "territory", "label", "display")).build();
		assertThat(mapped.source()).isEqualTo("orders");
		assertThat(mapped.join().source()).isEqualTo("new_shops");
		assertThat(mapped.join().rightKey()).isEqualTo("shop_id");
		assertThat(mapped.join().extra().get(0).leftKey()).isEqualTo("territory");
		assertThat(mapped.join().extra().get(0).source()).isEqualTo("shops");
		assertThat(mapped.relatedFields()).containsEntry("related_name","display");
		assertThat(old.join().extra().get(0).leftKey()).isEqualTo("province");
	}

	@Test
	void aggregateComparisonReadsHiveBigintsWithoutFloatingPointLoss() throws Exception {
		var rs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
		org.mockito.Mockito.when(rs.getString(3)).thenReturn("9007199254740993");
		assertThat(Explorer.aggregateValue(rs,3,true)).isEqualByComparingTo("9007199254740993");
		org.mockito.Mockito.verify(rs,org.mockito.Mockito.never()).getBigDecimal(3);
	}

	@Test
	void hiddenJoinKeysAndBothPartsOfACompositeKeyAreRequired() {
		var d = sales();
		var previous = SourceMapping.parts(d).get(0);
		var target = new Part(SourceMapping.Kind.MAIN, 0, "archive", "sales");
		var columns = fields("receipt", "shop_id", "fiscal", "region");
		var plan = SourceMapping.outline(d, previous, target, fields("code", "shop", "year"), columns, false);
		assertThat(plan.available()).hasSize(3);
		for (var invalid : List.of(Map.of("code","receipt"), Map.of("code","receipt","shop","shop_id","year","receipt"),
				Map.of("code","region","shop","shop_id","year","fiscal"))) {
			assertThatThrownBy(() -> new SourceMapping(d,plan,columns,invalid)).isInstanceOf(ResponseStatusException.class);
		}
		var mapped = new SourceMapping(d, plan, columns, Map.of("code","receipt","shop","shop_id","year","fiscal")).build();
		assertThat(mapped.join().leftKey()).isEqualTo("shop_id");
		assertThat(mapped.join().more()).containsExactly(new Pair("fiscal", "fiscal"));
		assertThat(mapped.fields().get(0).key()).isEqualTo("receipt");
		assertThat(mapped.fields().get(0).name()).isEqualTo("code");
	}

	@Test
	void mappingAFileUsesHeadersNotPhysicalOrdinals() {
		var one = new Field("col_1", "实收", Role.MEASURE, "DECIMAL");
		var two = new Field("col_2", "成本", Role.MEASURE, "DECIMAL");
		var d = new Definition("订单", "a", "imported", List.of(one,two), "逐笔");
		var before = SourceMapping.parts(d).get(0);
		var after = new Part(SourceMapping.Kind.MAIN, 0, "b", "imported");
		var list = List.of(new Field("col_1","成本", Role.MEASURE, "DECIMAL"),
			new Field("col_2","实收", Role.DIMENSION, "text"), new Field("col_3","实收", Role.MEASURE, "NUMERIC"));
		var plan = SourceMapping.outline(d,before,after,d.fields(),list,true);
		assertThat(plan.required().get(0).suggestion()).isEqualTo("col_3");
		assertThat(plan.required().get(1).suggestion()).isEqualTo("col_1");
		assertThat(plan.required().get(0).options()).doesNotContain("col_2");
	}

	@Test
	void remappingPrimaryTablePreservesAppendConversionAndFilters() {
		var number = new Field("val","金额",Role.MEASURE,"DECIMAL");
		var condition = new RowFilters.Rule(RowFilters.Mode.ALL,List.of(new RowFilters.Group(RowFilters.Mode.ANY,
			List.of(new RowFilters.Term("val",RowFilters.Op.GE,List.of("10"))))));
		var p = new Preparation.Spec(List.of(new Preparation.Append("backup","v",Map.of("val","value"))),
			List.of(new Preparation.Step("val",Preparation.Op.TO_NUMBER,null,null,"text")),
			List.of("val"),null,condition,List.of(),null);
		var d = new Definition("交款", "fact", "main", List.of(number), "逐笔", null,Map.of(),p);
		var target = new Part(SourceMapping.Kind.MAIN,0,"latest","v");
		var columns = List.of(new Field("raw","金额",Role.DIMENSION,"VARCHAR"));
		var plan = SourceMapping.outline(d, SourceMapping.parts(d).get(0), target, fields("val"),columns,false);
		var mapped = new SourceMapping(d,plan,columns,Map.of("val","raw")).build();
		assertThat(mapped.fields().get(0).type()).isEqualTo("DECIMAL");
		assertThat(Preparation.raw(mapped).fields().get(0).type()).isEqualTo("VARCHAR");
		assertThat(mapped.preparation().append().get(0).mapping()).containsEntry("raw","value");
		assertThat(mapped.preparation().filter().uses("raw")).isTrue();
		assertThat(mapped.preparation().keys()).containsExactly("raw");
		var append = new Part(SourceMapping.Kind.APPEND,1,"second","sales");
		var extra = SourceMapping.outline(mapped, SourceMapping.parts(mapped).get(1), append, fields("value"),fields("ref"),false);
		var revised = new SourceMapping(mapped, extra, fields("ref"), Map.of("value","ref")).build();
		assertThat(revised.preparation().append()).containsExactly(new Preparation.Append("second","sales",Map.of("raw","ref")));
		assertThat(revised.fields()).isEqualTo(mapped.fields());
	}
}
