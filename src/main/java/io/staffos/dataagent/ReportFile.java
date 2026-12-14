package io.staffos.dataagent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class ReportFile {
	private ReportFile() {
	}

	private static final String[] COLUMNS = { "分组", "本期", "对比期", "差额", "变化率 (%)", "占比 (%)" };

	private static List<String> paragraphs(Reports.Report report) {
		var r = report.result();
		var lines = new ArrayList<String>();
		lines.add(report.title());
		lines.add((r.query().start() == null ? "全部可用日期" : r.query().start() + " 至 " + r.query().end() + "（不含）") + "  ·  " + r.dataset() + "  ·  " + r.metric().spec().name() + " v" + r.metric().version());
		lines.add(report.summary());
		lines.addAll(report.evidence());
		lines.add("数据依据 · " + (r.batch() == null ? "实时视图" : r.batch()) + "  ·  " + r.metric().spec().meaning());
		return lines;
	}

	private static List<Object[]> rows(Explorer.Result r) {
		var list = new ArrayList<Object[]>();
		var items = new ArrayList<>(r.rows());
		items.add(0, r.total());
		for (var row : items) {
			String label = row.labels().isEmpty() ? "合计" : String.join(" / ", row.labels());
			list.add(new Object[] { label, row.value(), row.prior(), row.change(), row.growth(), row.share() });
		}
		return list;
	}

	static byte[] encode(Reports.Report report, boolean excel) {
		try (var out = new ByteArrayOutputStream()) {
			if (excel) sheet(report, out);
			else document(report, out);
			return out.toByteArray();
		} catch (IOException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
	}

	private static void sheet(Reports.Report report, ByteArrayOutputStream out) throws IOException {
		try (var book = new XSSFWorkbook()) {
			var sheet = book.createSheet("分析报告");
			var label = book.createCellStyle();
			label.setFillForegroundColor(IndexedColors.DARK_TEAL.getIndex());
			label.setFillPattern(FillPatternType.SOLID_FOREGROUND);
			var font = book.createFont();
			font.setBold(true);
			font.setColor(IndexedColors.WHITE.getIndex());
			label.setFont(font);
			var wrap = book.createCellStyle();
			wrap.setWrapText(true);
			int n = 0;
			for (var line : paragraphs(report)) {
				var row = sheet.createRow(n);
				row.setHeightInPoints(n == 0 ? 32 : 38);
				var cell = row.createCell(0);
				cell.setCellValue(line);
				cell.setCellStyle(n == 0 ? label : wrap);
				sheet.addMergedRegion(new CellRangeAddress(n, n, 0, COLUMNS.length - 1));
				n++;
			}
			var header = sheet.createRow(n++);
			for (int i = 0; i < COLUMNS.length; i++) {
				sheet.setColumnWidth(i, 20 * 256);
				var cell = header.createCell(i);
				cell.setCellValue(COLUMNS[i]);
				cell.setCellStyle(label);
			}
			sheet.createFreezePane(1, n);
			for (var values : rows(report.result())) {
				var row = sheet.createRow(n++);
				for (int i = 0; i < values.length; i++) {
					var cell = row.createCell(i);
					if (values[i] instanceof BigDecimal num && num.precision() <= 15) cell.setCellValue(num.doubleValue());
					else cell.setCellValue(values[i] == null ? "—" : values[i].toString());
				}
			}
			book.write(out);
		}
	}

	private static void document(Reports.Report report, ByteArrayOutputStream out) throws IOException {
		try (var doc = new XWPFDocument()) {
			boolean first = true;
			for (String line : paragraphs(report)) {
				var p = doc.createParagraph();
				p.setSpacingAfter(140);
				var run = p.createRun();
				run.setBold(first);
				run.setFontSize(first ? 20 : 11);
				run.setColor(first ? "15513A" : "27372F");
				run.setText(line);
				first = false;
			}
			var table = doc.createTable(1, COLUMNS.length);
			table.setWidth("100%");
			table.getRow(0).setRepeatHeader(true);
			for (int i = 0; i < COLUMNS.length; i++) {
				var cell = table.getRow(0).getCell(i);
				cell.setColor("D6E9DF");
				cell.setText(COLUMNS[i]);
			}
			for (var values : rows(report.result())) {
				var row = table.createRow();
				for (int i = 0; i < values.length; i++) row.getCell(i).setText(values[i] == null ? "—" : values[i].toString());
			}
			doc.write(out);
		}
	}
}
