package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Explorer.Compare;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Engine;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;
import io.staffos.dataagent.Warehouse.Table;

class ScanPlanTest {
	private final Actor actor = new Actor(new SalesScope(1,101,List.of("华东"),List.of("线上"),List.of(SalesPlan.Metric.NET),
		List.of(SalesPlan.Dimension.REGION),true,true,true),null,Set.of(),List.of(),true);
	private final Definition model = new Definition("订单","orders","orders_v",List.of(
		new Field("region","区域",Role.DIMENSION,"text"),new Field("sold_on","业务日",Role.TIME,"date"),
		new Field("shop","门店",Role.DIMENSION,"varchar"),new Field("cost","成本",Role.MEASURE,"int"),
		new Field("related_label","分类",Role.DIMENSION,"varchar")),"订单",
		new ModelJoin.Relation("product_v","sku","id",ModelJoin.Kind.LEFT,"catalog",List.of(),List.of()),
		Map.of("related_label","title"));
	private final LocalDate start = LocalDate.parse("2026-02-01");

	private ScanPlan plan(Compare compare, int days, Map<String,String> filters) {
		return ScanPlan.validated(actor,model,new ScanPlan.Trial("sold_on",start,start.plusDays(days),compare,filters,List.of("cost")));
	}

	@Test
	void mergeOnlyContiguousPeriodsAndKeepGaps() {
		assertThat(plan(Compare.NONE,7,Map.of()).ranges()).containsExactly(new Explorer.Interval(start,start.plusDays(7)));
		assertThat(plan(Compare.PREVIOUS,7,Map.of()).ranges()).containsExactly(new Explorer.Interval(start.minusDays(7),start.plusDays(7)));
		assertThat(plan(Compare.YEAR,7,Map.of()).ranges()).hasSize(2);
		assertThat(plan(Compare.YEAR,366,Map.of()).ranges()).containsExactly(new Explorer.Interval(start.minusYears(1),start.plusDays(366)));
	}

	@Test
	void bindDataAsParametersAndKeepLeftJoinConditionAfterAssociation() {
		var plan = plan(Compare.YEAR,1,Map.of("shop","Alice's shop","related_label","配件"));
		assertThat(plan.columns()).containsExactlyInAnyOrder("shop","related_label","sold_on","cost");
		assertThat(plan.project(model).relatedFields()).containsEntry("related_label","title");
		var args = new HashMap<String,Object>();
		var sql = plan.main(model).bind(new Table(null,"orders_v",Engine.MYSQL),args);
		assertThat(sql).contains("`shop`=:scanFilter0"," OR ","`sold_on`<:scanTo1")
			.doesNotContain("related_label","Alice","配件");
		assertThat(args).containsEntry("scanFilter0","Alice's shop").hasSize(5);
		assertThat(plan(Compare.NONE,1,Map.of()).project(model).relatedFields()).isEmpty();
	}

	@Test
	void rejectOutsideScopeOrInvalidFilter() {
		assertThatThrownBy(()->plan(Compare.NONE,1,Map.of("region","华北")))
			.isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(403));
		for (String key : List.of("tenant_id","cost","unknown","sold_on"))
			assertThatThrownBy(()->plan(Compare.NONE,1,Map.of(key,"1"))).isInstanceOf(ResponseStatusException.class);
		assertThatThrownBy(()->plan(Compare.NONE,367,Map.of())).isInstanceOf(ResponseStatusException.class);
	}
}
