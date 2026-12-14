package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.server.ResponseStatusException;
import io.staffos.dataagent.Explorer.Compare;
import io.staffos.dataagent.Explorer.Query;
import io.staffos.dataagent.Semantics.Edit;
import io.staffos.dataagent.Semantics.Review;
import io.staffos.dataagent.Semantics.Spec;
import io.staffos.dataagent.Semantics.Op;
import io.staffos.dataagent.StaffAccess.Actor;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExplorerTest {
	@Autowired Explorer explorer;
	@Autowired Reports reports;
	@Autowired Metadata meta;
	@Autowired Semantics semantics;

	private Actor actor(long uid) {
		var s = SalesScope.demo("华东,华北");
		var scope = new SalesScope(1, uid, s.regions(), s.channels(), s.metrics(), s.dimensions(), true, true, true);
		return new Actor(scope, null, Set.of("analytics:data:read", "analytics:data:manage", "analytics:metric:read", "analytics:metric:edit",
			"analytics:metric:publish", "analytics:explore:run", "analytics:report:read", "analytics:report:run", "analytics:report:subscribe"), List.of(), true);
	}

	private final LocalDate end = LocalDate.of(2026, 12, 14);
	private Query query(String key, Map<String, String> filters) {
		return new Query(key, List.of("region"), filters, "posted_day", end.minusWeeks(1), end, Compare.PREVIOUS);
	}

	@Test
	void thirtyChecksFromLedger() {
		String[][] values = {
			{"90000000","105000000","45000000"}, {"10000000","5000000","10000000"}, {"80000000","100000000","35000000"},
			{"3","4","2"}, {"2","1","2"}, {"30000000","26250000","22500000"}, {"5000000","5000000","5000000"},
			{"11.111111","4.761905","22.222222"}, {"45000000","40000000","35000000"}, {"10000000","15000000","10000000"}
		};
		int i = 0;
		for (var release : Semantics.SALES) {
			var result = explorer.run(actor(11), query(release.key(), Map.of()));
			var filtered = explorer.run(actor(11), query(release.key(), Map.of("region", "华东")));
			assertThat(result.total().value()).isEqualByComparingTo(values[i][0]);
			assertThat(result.total().prior()).isEqualByComparingTo(values[i][1]);
			assertThat(filtered.total().value()).isEqualByComparingTo(values[i][2]);
			i++;
		}
		assertThat(i).isEqualTo(10);
	}

	@Test
	void rankShareAndDimensions() {
		var r = explorer.run(actor(11), query("NET@2", Map.of()));
		assertThat(r.rows().get(0).labels()).containsExactly("华北");
		assertThat(r.rows().get(0).share()).isEqualByComparingTo("56.25");
		assertThat(r.rows().get(0).rank()).isOne();
		assertThat(r.total().growth()).isEqualByComparingTo("-20");
		assertThatThrownBy(() -> explorer.run(actor(11), query("NET@2", Map.of("region", "华南")))).isInstanceOf(ResponseStatusException.class);
		assertThatThrownBy(() -> explorer.run(actor(11), query("NET@2", Map.of("tenant_id", "2")))).isInstanceOf(ResponseStatusException.class);
		assertThatThrownBy(() -> explorer.run(actor(11), query("NET@1", Map.of()))).isInstanceOf(ResponseStatusException.class);
	}

	@Test
	void reportsAndDelivery() throws Exception {
		var a = actor(31);
		var t = new Reports.Template("销售周报", "NET@2", "region", "posted_day", Reports.Cycle.WEEK, 20);
		var report = reports.run(a, new Reports.Input(t, null, null));
		assertThat(report.anomaly()).isTrue();
		assertThat(report.summary()).contains("-20%");
		for (boolean excel : List.of(true, false)) {
			byte[] bytes = ReportFile.encode(report, excel);
			assertThat(bytes.length).isGreaterThan(1000);
			try (var in = new java.io.ByteArrayInputStream(bytes)) {
				if (excel) {
					try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(in)) {
						assertThat(workbook.getSheetAt(0).getRow(0).getCell(0).getStringCellValue()).isEqualTo("销售周报");
					}
				} else {
					try (var doc = new org.apache.poi.xwpf.usermodel.XWPFDocument(in)) {
						assertThat(doc.getTables().get(0).getRows()).hasSize(4);
					}
				}
			}
		}
		var sub = reports.subscribe(a, new Reports.Update(null, 0, new Reports.Subscription(t, true, 9)));
		meta.deliver(end, 9);
		meta.deliver(end, 10);
		assertThat(reports.directory(a).notices()).containsExactly(new Reports.Notice(sub.id(), 1, end));
		assertThat(reports.directory(actor(32)).notices()).isEmpty();
		assertThat(reports.run(a, new Reports.Input(null, sub.id(), end)).summary()).isEqualTo(report.summary());
		reports.subscribe(a, new Reports.Update(sub.id(), 1, new Reports.Subscription(t, false, 9)));
		assertThat(reports.directory(a).notices()).isEmpty();
	}

	@Test
	void approvalAndRollback() {
		var a = actor(11);
		var b = actor(12);
		var spec = new Spec("资金流水", List.of("收退合计"), "收款加退款", "分", "sales", 1, Op.ADD, null, null, null, "PAID@1", "REFUND@1");
		var draft = meta.atomic(() -> semantics.edit(a, new Edit(null, 0, "submit", spec, null)));
		var review = new Review(draft.id(), 1, true, "账本对账通过");
		assertThatThrownBy(() -> meta.atomic(() -> semantics.review(a, review))).isInstanceOf(ResponseStatusException.class);
		meta.atomic(() -> semantics.review(b, review));
		assertThat(explorer.run(a, query(draft.id() + "@1", Map.of())).total().value()).isEqualByComparingTo("100000000");
		meta.atomic(() -> semantics.edit(a, new Edit(draft.id(), 2, "restore", null, 1)));
		var next = meta.atomic(() -> semantics.review(b, new Review(draft.id(), 3, true, "已复核历史口径")));
		assertThat(next.body().active().version()).isEqualTo(2);
		assertThatThrownBy(() -> explorer.run(a, query(draft.id() + "@1", Map.of()))).isInstanceOf(ResponseStatusException.class);
	}
}
