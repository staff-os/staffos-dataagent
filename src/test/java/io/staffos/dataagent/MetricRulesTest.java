package io.staffos.dataagent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Calculations.Formula;
import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.Semantics.Op;
import io.staffos.dataagent.Semantics.Release;
import io.staffos.dataagent.Semantics.Spec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MetricRulesTest {
	private Release metric(String name, Op op, String key, String lhs, String rhs) {
		return new Release(name,1,new Spec(name,List.of(),name,"分","sales",1,op,key,null,null,lhs,rhs),1,2,"对账");
	}

	private Definition model() {
		var formulas = List.of(
			new Formula("yuan","元",Calculations.Op.DIVIDE,"cents",null,"100",null,null,null),
			new Formula("ratio","逐笔占比",Calculations.Op.DIVIDE,"yuan","base",null,null,null,null),
			new Formula("adjusted","调整后",Calculations.Op.MULTIPLY,"ratio",null,"10",null,null,null));
		var prep = new Preparation.Spec(List.of(),List.of(),List.of(),null,null,formulas,null);
		return new Definition("销售","s","v",List.of(),"一笔",null,Map.of(),prep);
	}

	@Test
	void tracksRatiosThroughCalculationsAndExpressions() {
		var d = model();
		assertThat(MetricRules.ratios(d)).containsExactlyInAnyOrder("ratio","adjusted");
		var tree = new LinkedHashMap<String,Release>();
		var a = metric("a",Op.SUM,"yuan",null,null);
		var b = metric("b",Op.AVG,"adjusted",null,null);
		var c = metric("c",Op.ADD,null,"a@1","b@1");
		for (var r : List.of(a,b,c)) tree.put(r.key(),r);
		var p = MetricRules.policies(d,tree);
		assertThat(p.get(a.key()).additive()).isTrue();
		assertThat(p.get(b.key()).rowRatio()).isTrue();
		assertThat(p.get(c.key()).rowRatio()).isTrue();
		assertThat(p.get(c.key()).additive()).isFalse();
		var assessment = MetricRules.assess(d,c,tree,List.of(),List.of());
		assertThatThrownBy(() -> assessment.approve(false)).isInstanceOf(ResponseStatusException.class);
		assessment.approve(true);
	}

	@Test
	void equivalentIgnoresLabelsButHonoursVersionsAndDirection() {
		var same = metric("等价",Op.ADD,null,"b@1","a@1");
		var a = metric("总额",Op.ADD,null,"a@1","b@1");
		assertThat(MetricRules.same(a.spec(),same.spec())).isTrue();
		assertThat(MetricRules.same(a.spec(),metric("升版",Op.ADD,null,"a@2","b@1").spec())).isFalse();
		for (var op : Set.of(Op.SUBTRACT,Op.PERCENT,Op.DIVIDE))
			assertThat(MetricRules.same(metric("前",op,null,"a","b").spec(),metric("后",op,null,"b","a").spec())).isFalse();
		assertThat(MetricRules.same(Semantics.SALES.get(0).spec(),Semantics.SALES.get(1).spec())).isFalse();
	}

	@Test
	void tenSalesMetricsShareTheSameRules() {
		var map = new LinkedHashMap<String,Release>();
		Semantics.SALES.forEach(r->map.put(r.key(),r));
		var result=MetricRules.policies(model(),map);
		assertThat(result.keySet().stream().filter(k->result.get(k).additive()).toList())
			.containsExactlyInAnyOrder("PAID@1","REFUND@1","NET@2","PAY_COUNT@1","RETURN_COUNT@1");
	}
}
