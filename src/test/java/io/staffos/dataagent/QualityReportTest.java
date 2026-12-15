package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Warehouse.Engine;
import io.staffos.dataagent.Warehouse.Table;

class QualityReportTest {
	private final SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:h2:mem:;DATABASE_TO_LOWER=TRUE",true);
	private final JdbcTemplate db = new JdbcTemplate(source);
	private final LocalDate today = LocalDate.parse("2026-09-03");
	private final Table table = new Table(null,"fact_snapshot",Engine.POSTGRESQL);
	private final QualityReport.Basis prior = new QualityReport.Basis("基线",2,"pay",new BigDecimal("-100.00"));

	@BeforeEach void ready() {
		db.execute("CREATE TABLE fact_snapshot(k int,d date,pay numeric(12,2),n varchar)");
		db.update("INSERT INTO fact_snapshot VALUES(1,DATE '2026-09-01',-80,NULL),(1,DATE '2026-09-02',-40,'ok')");
	}

	@AfterEach void close() {
		source.destroy();
	}

	private QualityReport evaluate(QualityReport.Basis base) {
		var rules = new QualityRules(List.of("k","d"),List.of(new QualityRules.Coverage("n",new BigDecimal("50.00"))),
			new QualityRules.Freshness("d",1),BigDecimal.ZERO,new QualityRules.Drift("pay",new BigDecimal("20.00")));
		var policy = new RefreshPolicy(0,null,1,1,List.of("k"),null,rules);
		return QualityReport.evaluate(db,table,policy,base,today,"候选");
	}

	@Test void fullBatchEqualityAndNegativeBaseline() {
		var result = evaluate(prior);
		assertThat(result.passed()).isTrue();
		assertThat(result.checks()).hasSize(7);
		assertThat(result.accepted().total()).isEqualByComparingTo("-120");
		assertThat(evaluate(null).checks().stream().filter(QualityReport.Check::initial)).hasSize(2);
		db.update("UPDATE fact_snapshot SET pay=-40.01 WHERE n='ok'");
		assertThat(evaluate(prior).passed()).isFalse();
		assertThat(evaluate(prior).accepted()).isEqualTo(prior);
	}

	@Test void zeroBaselineAndBadDates() {
		var zero = new QualityReport.Basis("旧",2,"pay",BigDecimal.ZERO);
		assertThat(evaluate(zero).reason()).contains("基线为零");
		db.update("UPDATE fact_snapshot SET pay=0");
		assertThat(evaluate(zero).passed()).isTrue();
		db.update("UPDATE fact_snapshot SET d=DATE '2026-09-04' WHERE n='ok'");
		assertThat(evaluate(zero).reason()).contains("未来日期");
		db.update("UPDATE fact_snapshot SET d=DATE '2026-08-01' WHERE n='ok'");
		assertThat(evaluate(zero).reason()).contains("数据新鲜度");
	}

	@Test void reportAllProblemsAndNeverAcceptBadBatch() {
		db.update("INSERT INTO fact_snapshot VALUES(1,DATE '2026-09-01',1,NULL),(NULL,NULL,NULL,NULL)");
		var result = evaluate(prior);
		assertThat(result.checks().stream().filter(c->!c.passed()).map(QualityReport.Check::rule))
			.contains("必填","缺失率","组合唯一键","行数波动");
		assertThat(result.candidate().batch()).isNull();
		assertThat(result.accepted()).isEqualTo(prior);
		db.execute("DELETE FROM fact_snapshot");
		var empty = evaluate(prior);
		assertThat(empty.checks().stream().filter(c->!c.passed()).map(QualityReport.Check::rule))
			.contains("行数","缺失率","数据新鲜度","合计波动");
	}

	@Test void invalidPercentOrDuplicateKey() {
		var d = new Datasets.Definition("测试","x","t",List.of(new Warehouse.Field("x","维度",Warehouse.Role.DIMENSION,"text")),"一行");
		for (var value : List.of("10000.01","-1","0.005","1E+100")) {
			var rules = new QualityRules(null,null,null,new BigDecimal(value),null);
			assertThatThrownBy(()->rules.validate(d,RefreshPolicy.DEFAULT)).isInstanceOf(ResponseStatusException.class);
		}
		var repeated = new QualityRules(List.of("x","x"),null,null,null,null);
		assertThatThrownBy(()->repeated.validate(d,RefreshPolicy.DEFAULT)).isInstanceOf(ResponseStatusException.class);
	}
}
