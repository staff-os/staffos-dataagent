
package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.SalesPlan.Dimension;
import io.staffos.dataagent.SalesPlan.Metric;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SalesTest {
	private final SalesPlan base = new SalesPlan(Metric.NET, Dimension.REGION, null, null);
	@Autowired
	private SalesService service;
	private final SalesScope all = SalesScope.demo("华东,华北");

	private SalesService.Analysis query(SalesScope scope, SalesPlan plan) {
		return service.query(scope, plan, service.snapshot(scope));
	}

	@LocalServerPort
	private int port;

	@Test
	void ledgerReconciles() {

		var result = query(all, base);
		assertThat(result.total().previous()).containsEntry(Metric.PAID, 105000000L).containsEntry(Metric.REFUND, 5000000L);
		assertThat(result.total().current()).containsEntry(Metric.PAID, 90000000L).containsEntry(Metric.REFUND, 10000000L);
		assertThat(result.total().delta()).isEqualTo(-20000000L);
		assertThat(result.rows()).extracting(SalesService.Row::delta).containsExactlyInAnyOrder(-25000000L, 5000000L);
		assertThat(query(all, base.interpret("按渠道拆分", all)).total()).isEqualTo(result.total());
	}

	@Test
	void scopeCannotBeWidened() {
		SalesScope east = SalesScope.demo("华东");
		assertThat(east.regions()).containsExactly("华东");
		assertThat(query(east, base).total().current().get(Metric.NET)).isEqualTo(35000000L);
		assertThatThrownBy(() -> query(east, base.interpret("华北净额", all))).isInstanceOfSatisfying(ResponseStatusException.class,
			ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
		assertThatThrownBy(() -> SalesScope.demo("")).isInstanceOf(ResponseStatusException.class);
	}

	@Test
	void followUpKeepsContext() {
		SalesPlan east = base.interpret("上周华东退款金额是多少？", all);
		SalesPlan online = east.interpret("只看线上", all);
		assertThat(online).isEqualTo(new SalesPlan(Metric.REFUND, Dimension.REGION, "华东", "线上"));
		assertThat(query(SalesScope.demo("华东"), online).total().delta()).isEqualTo(5000000L);
		assertThat(online.interpret("全部渠道", all)).isEqualTo(east);
	}

	@Test
	void missingRowsAreNotZero() {
		var result = query(SalesScope.demo("华北"), base.interpret("线上净额", all));
		assertThat(result.rows()).isEmpty();
		assertThat(result.total()).isNull();
	}

	@Test
	void rejectUnknownQuestions() {
		for (String q : new String[] { "本月华东净额", "上周业绩", "华南净额", "", "净额同比" }) {
			assertThatThrownBy(() -> base.interpret(q, all)).isInstanceOf(ResponseStatusException.class);
		}
	}

	@Test
	void httpContract() throws Exception {
		String plan = "{\"metric\":\"NET\",\"groupBy\":\"REGION\"}";
		var response = post("{\"plan\":" + plan + ",\"question\":\"上周净销售额比前一周少多少，哪个区域影响最大？\"}");
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).contains("-20000000", "2026-12-14");
		assertThat(post("{\"plan\":" + plan + ",\"tenantId\":2}").statusCode()).isEqualTo(400);
		assertThat(post("{\"plan\":{\"metric\":\"OTHER\",\"groupBy\":\"REGION\"}}").statusCode()).isEqualTo(400);
		assertThat(post("{\"plan\":{\"metric\":0,\"groupBy\":\"REGION\"}}").statusCode()).isEqualTo(400);
	}

	private HttpResponse<String> post(String json) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/analytics/demo/query"))
			.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)).build();
		return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
	}
}
