package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.FileIntake.Options;
import io.staffos.dataagent.FileIntake.Preview;
import io.staffos.dataagent.FileSources.Kind;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Engine;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FileIntakeTest {
	@Autowired FileIntake intake;
	@Autowired ObjectMapper json;
	@Autowired FileSources files;
	@Autowired Metadata meta;

	private Actor actor(long tenant, long uid) {
		var data = SalesScope.demo("华东");
		var scope = new SalesScope(tenant, uid, data.regions(), data.channels(), data.metrics(), data.dimensions(), false, false, false);
		return new Actor(scope, null, Set.of("analytics:data:read", "analytics:data:manage", "analytics:data:import"), List.of(), true);
	}

	private Options options(String action, String proof) {
		return new Options("接入验证", Engine.CSV, "华东", "线上", 1, 2, action, null, proof);
	}

	@Test
	void sheetTitlesAndOriginalRowsSurviveErrors() throws Exception {
		try (var book = new XSSFWorkbook()) {
			book.createSheet("说明");
			var sheet = book.createSheet("营业额");
			sheet.createRow(1).createCell(0).setCellValue("业务日期");
			sheet.createRow(3).createCell(0).setCellValue("2024-02-29");
			sheet.createRow(7).createCell(0).setCellFormula("1+1");
			var data = new ByteArrayOutputStream();
			book.write(data);
			var form = new MockMultipartFile("file", "sales.xlsx", null, data.toByteArray());
			var options = new Options("上传", Engine.EXCEL, "华东", "线上", 2, 2, "preview", null, null);
			var pre = (Preview) intake.execute(actor(48, 6), options, form, () -> {});
			assertThat(pre.sheets()).containsExactly("说明", "营业额");
			assertThat(pre.issues()).containsExactly(new FileTableReader.Issue(8, 1, "不执行公式，请复制为值再上传"));
			assertThat(pre.proof()).isNull();
			sheet.removeRow(sheet.getRow(7));
			data.reset();
			book.write(data);
			var parsed = FileTableReader.read(Engine.EXCEL, "销售.xlsx", data.toByteArray(), 2, 2, new ArrayList<>());
			assertThat(parsed.numbers()).containsExactly(4);
			assertThat(parsed.snapshot().columns().get(0).kind()).isEqualTo(Kind.DATE);
		}
	}

	@Test
	void mixedColumnChecksBeyondVisibleRowsAndKeepsCodes() {
		String csv = "\ufeff说明\n编号,营业日,金额\n" + "00042,2024-02-29,42.33\n".repeat(6)
			+ "\n\"含\n换行\",2023-02-29,003\n" + "0,无,0.001\n".repeat(24);
		var source = FileTableReader.read(Engine.CSV, "sales.csv", csv.getBytes(StandardCharsets.UTF_8), 1, 2, new ArrayList<>());
		assertThat(source.snapshot().columns()).allMatch(c -> c.kind() == Kind.TEXT);
		assertThat(FileLayout.samples(source)).hasSize(5);
		var check = FileLayout.check(source, 2, new FileLayout.Choice[]{
			new FileLayout.Choice("col_1", "编码", Kind.TEXT, true),
			new FileLayout.Choice("col_2", "营业日", Kind.DATE, true),
			new FileLayout.Choice("col_3", "收款", Kind.NUMBER, true)
		}, true);
		assertThat(check.errors()).isEqualTo(26);
		assertThat(check.issues()).hasSize(20);
		assertThat(check.issues().get(0).row()).isEqualTo(10);
		assertThat(check.columns().get(2).incompatible()).isOne();
		assertThatThrownBy(() -> FileLayout.project(source, check)).isInstanceOf(ResponseStatusException.class);
		assertThat(source.rows().get(0).get(0)).isEqualTo("00042");
	}

	@Test
	void noExtraViewPermissionAndRevocationDuringImportLeavesNoFile() throws Exception {
		var actor = actor(49, 2);
		var form = new MockMultipartFile("file", "a.csv", null, "说明\n品名,金额\n样本,123".getBytes(StandardCharsets.UTF_8));
		var before = files.bindings(49);
		var pre = (Preview) intake.execute(actor, options("preview", null), form, () -> {});
		assertThat(pre.proof()).isNotNull();
		assertThat(pre.samples()).isEmpty();
		assertThat(pre.columns()).allMatch(c -> c.counts() == null);
		assertThatThrownBy(() -> intake.execute(actor, options("confirm", pre.proof()), form, () -> { throw SalesScope.denied(); }))
			.isInstanceOf(ResponseStatusException.class);
		assertThat(files.bindings(49)).isEqualTo(before);
		assertThat(meta.list(49, "source", Datasets.Source.class)).isEmpty();
		assertThatThrownBy(() -> intake.execute(actor, options("confirm", pre.proof()), form, () -> {}))
			.isInstanceOf(ResponseStatusException.class);
	}

	@Test
	void rejectsSameShapeSwappedContentAtReadAndRestore(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
		var owner = actor(51, 2);
		var left = files.stage(owner, Engine.CSV, "a.csv",
			new java.io.ByteArrayInputStream("金额\n150".getBytes(StandardCharsets.UTF_8)), 1, "华东", "线上");
		var right = files.stage(owner, Engine.CSV, "b.csv",
			new java.io.ByteArrayInputStream("金额\n999".getBytes(StandardCharsets.UTF_8)), 1, "华东", "线上");
		meta.atomic(() -> { files.register(owner, left); return true; });
		try {
			var spec = new FileRecovery.Entry(owner.tenant(), left.key(), 1,
				List.of(new FileRecovery.Column("col_1", Kind.NUMBER)), left.snapshot().checksum());
			var expected = json.writeValueAsBytes(spec);
			var src = files.directory().resolve(left.key() + ".mv.db");
			var swap = files.directory().resolve(right.key() + ".mv.db");
			var copy = java.nio.file.Files.copy(src, root.resolve(src.getFileName()));
			FileRecovery.verify(root, new java.io.ByteArrayInputStream(expected));
			assertThat(files.use(owner.tenant(), left.key(), "imported", Warehouse.Table::fields)).isNotEmpty();
			java.nio.file.Files.copy(swap, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			assertThatThrownBy(() -> FileRecovery.verify(root, new java.io.ByteArrayInputStream(expected))).isInstanceOf(IllegalStateException.class);
			java.nio.file.Files.copy(swap, src, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			assertThatThrownBy(() -> files.use(owner.tenant(), left.key(), "imported", Warehouse.Table::fields))
				.isInstanceOf(Warehouse.ConnectionUnavailable.class);
		} finally {
			meta.atomic(() -> { files.delete(owner, left.key()); return true; });
			files.discard(right.key());
		}
	}

	@Test
	void ticketExpiresIsBoundToUserAndAllowsOnlyOneCommit() {
		var owner = actor(30, 7);
		var clock = org.mockito.Mockito.mock(Clock.class);
		Instant now = Instant.parse("2026-06-30T00:00:00Z");
		org.mockito.Mockito.when(clock.instant()).thenReturn(now);
		var store = new FileIntake(null, null, files, json, clock);
		String first = store.issue(owner, "file1");
		assertThatThrownBy(() -> store.consume(actor(30, 6), first, "file1")).isInstanceOf(ResponseStatusException.class);
		assertThatThrownBy(() -> store.consume(actor(31, 7), first, "file1")).isInstanceOf(ResponseStatusException.class);
		assertThatThrownBy(() -> store.consume(owner, first, "other")).isInstanceOf(ResponseStatusException.class);
		var ok = new AtomicInteger();
		IntStream.range(0, 10).parallel().forEach(i -> {
			try {
				store.consume(owner, first, "file1");
				ok.incrementAndGet();
			} catch (ResponseStatusException e) {
				assertThat(e.getStatusCode().value()).isEqualTo(409);
			}
		});
		assertThat(ok.get()).isOne();
		String last = store.issue(owner, "file2");
		org.mockito.Mockito.when(clock.instant()).thenReturn(now.plusSeconds(600));
		assertThatThrownBy(() -> store.consume(owner, last, "file2")).isInstanceOf(ResponseStatusException.class);
	}
}
