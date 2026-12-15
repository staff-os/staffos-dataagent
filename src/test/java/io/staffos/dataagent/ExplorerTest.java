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
	@Autowired SourceWatch watch;
	@Autowired Explorer explorer;

	@Test
	void scheduledSchemaComparisonPreservesBaselineUntilReviewed() {
		var before = Map.of("a.region", "text", "a.n", "int");
		var after = Map.of("a.n", "bigint", "a.day", "date");
		assertThat(SourceWatch.compare(before, after)).containsExactly(
			new SourceWatch.Delta("a.day", null, "date"), new SourceWatch.Delta("a.n", "int", "bigint"),
			new SourceWatch.Delta("a.region", "text", null));
		var owner = actor(80);
		var old = new SourceWatch.Watch(1, 60, java.time.Instant.EPOCH, before, before, java.time.Instant.EPOCH, List.of(), 0);
		meta.save(owner, SourceWatch.KIND, "ledger", 0, old);
		watch.tick();
		var refreshed = watch.detail(1, "ledger").watch();
		assertThat(refreshed.body().baseline()).isEqualTo(before);
		assertThat(refreshed.body().latest()).hasSize(6);
		assertThat(refreshed.body().changes()).hasSize(8);
		assertThat(refreshed.body().next()).isAfter(refreshed.body().synced());
		watch.tick();
		assertThat(watch.detail(1, "ledger").watch().revision()).isEqualTo(refreshed.revision());
		var accept = new Datasets.Command("acceptSchema", "ledger", 1, null, null, null, null, refreshed.revision(), null);
		var current = meta.atomic(() -> watch.configure(owner, accept));
		assertThat(current.body().changes()).isEmpty();
		assertThat(current.body().baseline()).isEqualTo(refreshed.body().latest());
		assertThatThrownBy(() -> meta.atomic(() -> watch.configure(owner, accept))).isInstanceOf(ResponseStatusException.class);
		meta.save(owner, SourceWatch.KIND, "ledger", current.revision(), null);
	}
	@Autowired Reports reports;
	@Autowired Metadata meta;
	@Autowired Semantics semantics;
	@Autowired Datasets datasets;
	@Autowired FileSources files;

	private Actor actor(long uid) {
		var s = SalesScope.demo("华东,华北");
		var scope = new SalesScope(1, uid, s.regions(), s.channels(), s.metrics(), s.dimensions(), true, true, true);
		return new Actor(scope, null, Set.of("analytics:data:read", "analytics:data:manage", "analytics:data:publish", "analytics:metric:read", "analytics:metric:edit",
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
	void legacyCatalogKeepsCurrentReleaseWhenNextVersionIsPublished() {
		var editor = actor(11);
		var reviewer = actor(12);
		var source = meta.save(editor, "source", null, 0, Map.of("name", "旧版销售连接", "binding", "ledger"));
		var previous = Map.of("name", "旧版模型", "source", source.id(), "view", "sales_event_v",
			"fields", datasets.sales(editor.tenant()).fields());
		var item = meta.save(editor, "dataset", null, 0, Map.of("draft", previous, "published", previous, "version", 3));
		var old = datasets.published(editor, item.id(), 3);
		var next = new Datasets.Definition("新版模型", old.source(), old.view(), old.fields(), "一笔入账事件");
		meta.atomic(() -> datasets.manage(editor, new Datasets.Command("submit", item.id(), 1, null, next, null)));
		meta.atomic(() -> datasets.review(reviewer, new Datasets.Review("approve", item.id(), 2, null)));
		assertThat(datasets.published(editor, item.id(), 3).name()).isEqualTo("旧版模型");
		assertThat(datasets.published(editor, item.id(), 4)).isEqualTo(next);
		assertThat(datasets.grantable(editor)).anyMatch(v -> v.ref().equals(item.id() + "@3") && v.legacy());
		assertThat(datasets.grantable(editor)).anyMatch(v -> v.ref().equals(item.id() + "@4") && !v.legacy());
	}

	@Test
	void importedCsvIsQueryableOnlyThroughThePublishedProjection() {
		var editor = actor(11);
		var reviewer = actor(12);
		var input = new java.io.ByteArrayInputStream("金额,客户编号,入账日\n100,001,2026-12-07\n230,002,2026-12-08\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		var batch = files.stage(editor, Warehouse.Engine.CSV, "sample.csv", input, 1, "华东", "线上");
		var source = meta.atomic(() -> datasets.registerFile(editor, batch, "合成订单文件"));
		@SuppressWarnings("unchecked")
		var fields = (List<Warehouse.Field>) datasets.manage(editor, new Datasets.Command("inspect", source.id(), 0, null, null, FileSources.VIEW));
		assertThat(fields).anyMatch(f -> f.name().equals("金额") && f.role() == Warehouse.Role.MEASURE);
		assertThat(fields).anyMatch(f -> f.name().equals("入账日") && f.role() == Warehouse.Role.TIME);
		assertThat(fields).anyMatch(f -> f.name().equals("客户编号") && f.role() == Warehouse.Role.DIMENSION);
		var definition = new Datasets.Definition("合成订单模型", source.id(), FileSources.VIEW, fields, "一行是一笔订单");
		var draft = (Metadata.Asset<?>) meta.atomic(() -> datasets.manage(editor, new Datasets.Command("submit", null, 0, null, definition, null)));
		meta.atomic(() -> datasets.review(reviewer, new Datasets.Review("approve", draft.id(), draft.revision(), null)));
		var spec = new Spec("文件订单金额", List.of(), "合成订单合计", "元", draft.id(), 1, Op.SUM, "col_1", null, null, null, null);
		var metric = meta.atomic(() -> semantics.edit(editor, new Edit(null, 0, "submit", spec, null)));
		meta.atomic(() -> semantics.review(reviewer, new Review(metric.id(), 1, true, "合成样本对平")));
		var query = new Query(metric.id() + "@1", List.of(), Map.of(), null, null, null, Compare.NONE);
		var codes = Set.of("analytics:data:read", "analytics:data:preview", "analytics:metric:read", "analytics:explore:run");
		var east = new SalesScope(1, 101, List.of("华东"), List.of("线上"), List.of(SalesPlan.Metric.NET), List.of(SalesPlan.Dimension.REGION), true, true, true);
		var west = new SalesScope(1, 102, List.of("华北"), List.of("线上"), List.of(SalesPlan.Metric.NET), List.of(SalesPlan.Dimension.REGION), true, true, true);
		var allowed = Map.of(draft.id() + "@1", List.of("col_1"));
		var member = new Actor(east, null, codes, List.of(), false, allowed);
		var other = new Actor(west, null, codes, List.of(), false, allowed);
		assertThat(explorer.run(member, query).total().value()).isEqualByComparingTo("330");
		assertThat(datasets.preview(member, draft.id(), 1).fields()).extracting(Warehouse.Field::key).containsExactly("col_1");
		assertThat(datasets.preview(other, draft.id(), 1).rows()).isEmpty();
		assertThatThrownBy(() -> files.use(2, batch.key(), FileSources.VIEW, Warehouse.Table::fields)).isInstanceOf(ResponseStatusException.class);
	}

	@Test
	void scheduledRefreshRequiresLiveAuthorizationAndCanResume() {
		var clock = new java.time.Clock() {
			java.time.Instant now = java.time.Instant.parse("2026-12-09T00:00:00Z");
			public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
			public java.time.Clock withZone(java.time.ZoneId zone) { return java.time.Clock.fixed(now, zone); }
			public java.time.Instant instant() { return now; }
		};
		var editor = actor(31);
		var codes = new java.util.HashSet<>(editor.codes());
		codes.addAll(List.of("analytics:data:accelerate", "analytics:data:preview", "analytics:data:profile"));
		var user = new Actor(editor.scope(), null, codes, List.of(), true);
		var input = new java.io.ByteArrayInputStream("业务日,金额,备注\n2026-12-07,1,甲\n2026-12-08,3,\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		var staged = files.stage(user, Warehouse.Engine.CSV, "test.csv", input, 1, "华东", "线上");
		var src = meta.atomic(() -> datasets.registerFile(user, staged, "自动刷新样本"));
		@SuppressWarnings("unchecked")
		var fields = (List<Warehouse.Field>) datasets.manage(user, new Datasets.Command("inspect", src.id(), 0, null, null, FileSources.VIEW));
		var d = new Datasets.Definition("刷新计划测试", src.id(), FileSources.VIEW, fields, "每天一行");
		var draft = (Metadata.Asset<?>) meta.atomic(() -> datasets.manage(user, new Datasets.Command("submit", null, 0, null, d, null)));
		meta.atomic(() -> datasets.review(actor(32), new Datasets.Review("approve", draft.id(), draft.revision(), null)));
		var plans = new RefreshPlans(meta, datasets, clock);
		var policy = new RefreshPolicy(5, "col_1", 1, 2, List.of("col_2"), "col_1");
		var settings = new Materializations.Request("settings", draft.id(), 1, null, null);
		var valid = new java.util.concurrent.atomic.AtomicBoolean(true);
		Runnable authorize = () -> { if (!valid.get()) throw SalesScope.denied(); };
		java.util.function.Supplier<RefreshPlans.Info> get = () -> (RefreshPlans.Info) plans.manage(user, settings, authorize);
		plans.manage(user, new Materializations.Request("savePolicy", draft.id(), 1, 0, policy), authorize);
		plans.tick();
		assertThat(get.get().runs()).isEmpty();
		clock.now = clock.now.plusSeconds(300);
		plans.tick();
		assertThat(get.get().runs().get(0).loaded()).isEqualTo(2);
		valid.set(false);
		clock.now = clock.now.plusSeconds(300);
		plans.tick();
		valid.set(true);
		assertThat(get.get().next()).isNull();
		assertThat(get.get().runs()).hasSize(1);
		plans.manage(user, new Materializations.Request("resume", draft.id(), 1, 1, null), authorize);
		clock.now = clock.now.plusSeconds(300);
		plans.tick();
		assertThat(get.get().runs().get(0).loaded()).isEqualTo(1);
		assertThat(get.get().runs().get(0).automatic()).isTrue();
		var strict = new RefreshPolicy(0, "col_1", 1, 2, List.of("col_3"), null);
		plans.manage(user, new Materializations.Request("savePolicy", draft.id(), 1, 1, strict), authorize);
		assertThatThrownBy(() -> plans.manage(user, new Materializations.Request("refresh", draft.id(), 1, 2, null), authorize))
			.isInstanceOf(RefreshPolicy.Rejected.class);
		assertThat(get.get().runs().get(0).message()).contains("col_3");
	}

	@Test
	void excelImportsSelectedSheetAndRejectsFormula() throws Exception {
		try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
			book.createSheet("说明");
			var sheet = book.createSheet("订单");
			sheet.createRow(0).createCell(0).setCellValue("金额");
			var cell = sheet.createRow(1).createCell(0);
			cell.setCellValue(42);
			var data = new java.io.ByteArrayOutputStream();
			book.write(data);
			var parsed = FileSources.parse(Warehouse.Engine.EXCEL, "orders.xlsx", new java.io.ByteArrayInputStream(data.toByteArray()), 2);
			assertThat(parsed.snapshot().sheet()).isEqualTo("订单");
			assertThat(parsed.snapshot().columns().get(0).kind()).isEqualTo(FileSources.Kind.NUMBER);
			cell.setCellFormula("21+21");
			data.reset();
			book.write(data);
			assertThatThrownBy(() -> FileSources.parse(Warehouse.Engine.EXCEL, "orders.xlsx",
				new java.io.ByteArrayInputStream(data.toByteArray()), 2)).isInstanceOf(ResponseStatusException.class);
		}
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
		var total = explorer.run(a, query(draft.id() + "@1", Map.of()));
		assertThat(total.total().value()).isEqualByComparingTo("100000000");
		assertThat(total.policy().additive()).isTrue();
		assertThat(total.rows().get(0).share()).isEqualByComparingTo("55");
		meta.atomic(() -> semantics.edit(a, new Edit(draft.id(), 2, "restore", null, 1)));
		var next = meta.atomic(() -> semantics.review(b, new Review(draft.id(), 3, true, "已复核历史口径")));
		assertThat(next.body().active().version()).isEqualTo(2);
		assertThat(explorer.run(a, query(draft.id() + "@1", Map.of())).total()).isEqualTo(total.total());
		assertThat(semantics.library(a).retained().stream().map(Semantics.Release::key)).contains(draft.id() + "@1");
		assertThat(semantics.library(a).current().stream().map(Semantics.Release::key)).doesNotContain(draft.id() + "@1");
	}
	@Test
	void countDistinctVersionNodesWhenReturningToParents() {
		var editor=actor(81);
		var pair=new java.util.ArrayList<String>();
		// 16 个叶子、15 个求和节点，随后再复用同一子树两次。
		for (int i=0;i<31;i++) {
			var code="bound_"+i;
			var s=i<16 ? new Spec(code,List.of(),code,"分","sales",1,Op.SUM,"amount_cents",null,null,null,null)
				: new Spec(code,List.of(),code,"分","sales",1,Op.ADD,null,null,null,pair.remove(0),pair.remove(0));
			var release=new Semantics.Release(code,1,s,81,82,"边界");
			meta.save(editor,"release",release.key(),0,release);
			pair.add(release.key());
		}
		var valid=new Semantics.Release("bound_31",1,new Spec("父项",List.of(),"测试","分","sales",1,Op.ADD,null,null,null,pair.get(0),pair.get(0)),81,82,"边界");
		meta.save(editor,"release",valid.key(),0,valid);
		assertThat(semantics.dependencies(editor,valid)).hasSize(32);
		var extra=new Semantics.Release("bound_32",1,new Spec("父项二",List.of(),"测试","分","sales",1,Op.ADD,null,null,null,valid.key(),valid.key()),81,82,"边界");
		assertThatThrownBy(()->semantics.dependencies(editor,extra)).isInstanceOf(ResponseStatusException.class);
		for(int i=0;i<32;i++) meta.save(editor,"release","bound_"+i+"@1",1,null);
	}
}
