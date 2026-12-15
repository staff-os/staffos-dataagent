package io.staffos.dataagent;

import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import io.staffos.dataagent.MetricFilters.Conditions;
import io.staffos.dataagent.RowFilters.*;
import io.staffos.dataagent.Semantics.Spec;
import io.staffos.dataagent.Warehouse.Engine;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;
import static org.assertj.core.api.Assertions.*;

class MetricFiltersTest {
	private static final List<Field> COLUMNS = List.of(
		new Field("paid","销售额",Role.MEASURE,"decimal"),
		new Field("code","业务代码",Role.DIMENSION,"text"),
		new Field("day_key","日期",Role.TIME,"date"),
		new Field("channel","渠道",Role.DIMENSION,"text"));
	private static final StaffAccess.Actor OWNER = new StaffAccess.Actor(SalesScope.demo("华东"),null,Set.of(),List.of(),true);

	private Term term(String key, Op op, String... values) {
		return new Term(key,op,List.of(values));
	}

	private Spec metric(Mode mode, Term... terms) {
		var rule = new Rule(Mode.ALL,List.of(new Group(mode,List.of(terms))));
		return new Spec("金额",List.of(),"测试交易求和","元","sample",1,Semantics.Op.SUM,"paid",null,null,null,null,
			new Conditions(Mode.ALL,List.of(rule)));
	}

	@Test
	void termsAreBoundAndDoNotAlterTheQueryShape() {
		var value = "含 '、_、% 的值";
		var spec = metric(Mode.ANY,term("code",Op.STARTS,value),term("paid",Op.GE,"0.01"),
			term("day_key",Op.BETWEEN,"2026-12-05","2026-12-07"),term("channel",Op.IN,"线上","线下"));
		MetricFilters.validate(OWNER,spec,COLUMNS);
		var fields = COLUMNS.stream().collect(Collectors.toMap(Field::key,Function.identity()));
		for (var engine : Engine.values()) {
			var args = new HashMap<String,Object>();
			var sql = MetricFilters.sql(spec,new Warehouse.Table(null,"v",engine),fields,args,1);
			assertThat(sql).contains(" OR "," BETWEEN ",":mc1t0v0").doesNotContain(value,"2026-12-05","线上","0.01");
			assertThat(args).hasSize(6).containsValue(value);
			assertThat(sql).contains(switch (engine) {
				case CLICKHOUSE -> "position(";
				case MYSQL, HIVE -> "LOCATE(";
				default -> "POSITION(";
			});
		}
		assertThat(MetricFilters.keys(spec)).containsExactlyInAnyOrder("code","paid","day_key","channel");
	}

	@Test
	void onlyGroupingFieldsCanUseSumTables() {
		var safe = metric(Mode.ALL,term("channel",Op.NE,"线上"),term("day_key",Op.GE,"2026-01-01"));
		assertThat(MetricFilters.canUseSums(safe,COLUMNS)).isTrue();
		assertThat(Federation.family("Int64")).isEqualTo("number");
		assertThat(MetricFilters.canUseSums(metric(Mode.ALL,term("paid",Op.GT,"0")),COLUMNS)).isFalse();
		assertThat(MetricFilters.canUseSums(metric(Mode.ALL,term("bill_id",Op.NOT_NULL)),COLUMNS)).isFalse();
	}

	@Test
	void canonicalizesSetsAndRangesButKeepsBooleanMeaning() {
		var a = term("code",Op.EQ,"A");
		var b = term("code",Op.EQ,"B");
		var list = metric(Mode.ALL,term("code",Op.IN,"B","A","A"));
		assertThat(MetricRules.same(list,metric(Mode.ANY,a,b),COLUMNS)).isTrue();
		assertThat(MetricRules.same(list,metric(Mode.ALL,a,b),COLUMNS)).isFalse();
		assertThat(MetricRules.same(list,metric(Mode.ANY,term("code",Op.EQ,"A, B")),COLUMNS)).isFalse();
		assertThat(MetricRules.same(metric(Mode.ALL,term("paid",Op.BETWEEN,"00","100")),
			metric(Mode.ALL,term("paid",Op.LE,"100.0"),term("paid",Op.GE,"0")),COLUMNS)).isTrue();
	}

	@Test
	void deniesUnauthorisedConstantsAndOversizedTrees() {
		var terms = java.util.Collections.nCopies(6,new Term("code",Op.IN,java.util.Collections.nCopies(20,"A")));
		assertThatThrownBy(() -> MetricFilters.validate(OWNER,metric(Mode.ALL,terms.toArray(Term[]::new)),COLUMNS))
			.isInstanceOf(ResponseStatusException.class);
		assertThatThrownBy(() -> MetricFilters.validate(OWNER,metric(Mode.ALL,term("channel",Op.EQ,"未知")),COLUMNS))
			.isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(403));
		assertThat(MetricFilters.permitted(OWNER,metric(Mode.ALL,term("channel",Op.IN,"线上","未知")))).isFalse();
	}
}
