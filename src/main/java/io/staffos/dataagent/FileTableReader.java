package io.staffos.dataagent;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;

import org.apache.commons.csv.CSVFormat;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row.MissingCellPolicy;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.FileSources.Column;
import io.staffos.dataagent.FileSources.Kind;
import io.staffos.dataagent.FileSources.Parsed;
import io.staffos.dataagent.FileSources.Snapshot;
import io.staffos.dataagent.Warehouse.Engine;

/** 读取有限大小的输入。保留 Excel 原始行号、CSV 逻辑记录号，错误不包含单元格原值。 */
final class FileTableReader {
	private static final int MAX_ROWS = 10_000;
	private static final int MAX_COLUMNS = 48;
	private static final int MAX_VALUE = 512;
	private static final Pattern NUMBER = Pattern.compile("[+-]?(?:0|[1-9][0-9]{0,27})(?:\\.[0-9]{1,10})?");
	private static final Pattern DAY = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

	record Issue(int row, int column, String message) {}
	static final class Problem extends ResponseStatusException {
		final Issue issue;
		Problem(int row,int column,String reason) {
			super(HttpStatus.BAD_REQUEST);
			this.issue=new Issue(row,column,reason);
		}
	}

	private final int header;
	private final List<List<String>> rows = new ArrayList<>();
	private final List<Integer> numbers = new ArrayList<>();
	private List<String> names;

	private FileTableReader(int header) { this.header=header; }

	static Parsed read(Engine engine, String filename, byte[] bytes, int sheet, int header, List<String> sheets) {
		if (engine==null || !engine.file() || filename==null || sheet<1 || header<1 || header>50) throw SalesPlan.invalid();
		var reader = new FileTableReader(header);
		String lower = filename.toLowerCase(Locale.ROOT);
		try {
			if (bytes.length==0 || bytes.length>FileSources.MAX_BYTES) throw new Problem(0,0,"请选择非空且不超过 2 MiB 的文件");
			if (engine==Engine.CSV && lower.endsWith(".csv") && sheet==1) return reader.csv(bytes);
			if (engine==Engine.EXCEL && lower.endsWith(".xlsx")) {
				verifyExpansion(bytes);
				return reader.excel(bytes,sheet,sheets);
			}
			throw new Problem(0,0,"文件扩展名与所选来源不符，CSV 只支持第一个工作表");
		} catch (ResponseStatusException e) {
			throw e;
		} catch (IOException | UncheckedIOException | IllegalArgumentException | IllegalStateException
			| org.apache.poi.ooxml.POIXMLException e) {
			throw new Problem(0,0,engine==Engine.CSV ? "无法解析 CSV，请检查 UTF-8 编码、引号和分隔符" : "无法解析工作簿，请检查文件、压缩大小和加密设置");
		}
	}

	private Parsed csv(byte[] bytes) throws IOException {
		var utf8=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
		int offset=bytes.length>=3 && bytes[0]==(byte)0xef && bytes[1]==(byte)0xbb && bytes[2]==(byte)0xbf ? 3 : 0;
		try (var parser=CSVFormat.RFC4180.parse(new InputStreamReader(new ByteArrayInputStream(bytes,offset,bytes.length-offset),utf8))) {
			for (var record : parser) {
				int n=(int)record.getRecordNumber();
				if (n<header) continue;
				if (n==header) titles(record.toList());
				else row(n,record.toList());
			}
		}
		return result(Engine.CSV,null);
	}

	private static void verifyExpansion(byte[] bytes) throws IOException {
		try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
			byte[] buffer = new byte[8192];
			int count=0,total=0;
			while (zip.getNextEntry()!=null) {
				if (++count>128) throw new Problem(0,0,"工作簿压缩条目超过 128 项");
				for (int n; (n=zip.read(buffer))!=-1;) {
					total+=n;
					if (total>16*1024*1024) throw new Problem(0,0,"工作簿解压大小超过 16 MiB");
				}
			}
			if (count==0) throw new Problem(0,0,"未找到有效的 XLSX 工作簿");
		}
	}

	private Parsed excel(byte[] bytes, int sheetNumber, List<String> sheets) throws IOException {
		try (var book=WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
			for (int i=0;i<book.getNumberOfSheets();i++) sheets.add(book.getSheetName(i));
			if (sheetNumber>sheets.size()) throw new Problem(0,0,"工作表不存在，请重新选择");
			var sheet=book.getSheetAt(sheetNumber-1);
			var first=sheet.getRow(header-1);
			if (first==null || first.getLastCellNum()<1) throw new Problem(header,0,"未找到标题行");
			if (first.getLastCellNum()>MAX_COLUMNS) throw new Problem(header,MAX_COLUMNS+1,"最多支持 48 列");
			if (sheet.getLastRowNum()>MAX_ROWS+header-1) throw new Problem(MAX_ROWS+header+1,0,"标题后最多 10,000 行");
			var headers=new ArrayList<String>();
			for (int i=0;i<first.getLastCellNum();i++) {
				var cell=first.getCell(i,MissingCellPolicy.RETURN_BLANK_AS_NULL);
				if (cell==null || cell.getCellType()!=CellType.STRING) throw new Problem(header,i+1,"标题必须为非空文本");
				headers.add(cell.getStringCellValue().strip());
			}
			titles(headers);
			for (int r=header;r<=sheet.getLastRowNum();r++) {
				var record=sheet.getRow(r);
				if (record==null) continue;
				if (record.getLastCellNum()>names.size()) throw new Problem(r+1,names.size()+1,"数据超出标题列数");
				var values=new ArrayList<String>();
				for (int i=0;i<names.size();i++) {
					var cell=record.getCell(i,MissingCellPolicy.RETURN_BLANK_AS_NULL);
					values.add(cell==null ? "" : switch (cell.getCellType()) {
						case STRING -> cell.getStringCellValue();
						case NUMERIC -> DateUtil.isCellDateFormatted(cell) ? excelDate(cell.getLocalDateTimeCellValue())
							: java.math.BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros().toPlainString();
						case BOOLEAN -> Boolean.toString(cell.getBooleanCellValue());
						case FORMULA -> throw new Problem(r+1,i+1,"不执行公式，请复制为值再上传");
						default -> throw new Problem(r+1,i+1,"存在错误单元格，请改为文本、数值或日期");
					});
				}
				row(r+1,values);
			}
			return result(Engine.EXCEL,sheet.getSheetName());
		}
	}

	static boolean title(String name) {
		return Datasets.label(name) && name.chars().noneMatch(Character::isISOControl)
			&& !List.of("tenant_id","region","channel","batch_id","区域","渠道").contains(name.toLowerCase(Locale.ROOT));
	}

	private void titles(List<String> headers) {
		if (headers.isEmpty() || headers.size()>MAX_COLUMNS) throw new Problem(header,0,"标题行须包含 1 到 48 列");
		var unique = new HashSet<String>();
		for (int i=0;i<headers.size();i++) {
			String value=headers.get(i);
			if (!title(value)) throw new Problem(header,i+1,"标题空白、过长或使用了保留名称");
			if (!unique.add(value.toLowerCase(Locale.ROOT))) throw new Problem(header,i+1,"标题重复，不区分大小写");
		}
		names=headers;
	}

	private void row(int number, List<String> values) {
		if (values.stream().allMatch(String::isBlank)) return;
		if (values.size()!=names.size()) throw new Problem(number,Math.min(values.size(), names.size())+1,"数据列数和标题不一致");
		if (rows.size()==MAX_ROWS) throw new Problem(number,0,"最多支持 10,000 条数据");
		for (int i=0; i<values.size(); i++) {
			String value=values.get(i);
			if (value.length()>MAX_VALUE || value.indexOf(0)>=0) throw new Problem(number,i+1,"单元格超过 512 字符或含空字节");
		}
		numbers.add(number);
		rows.add(values.stream().map(String::strip).toList());
	}

	private Parsed result(Engine engine,String sheetName) {
		if (names==null) throw new Problem(header,0,"未找到标题行");
		if (rows.isEmpty()) throw new Problem(header,0,"标题后没有有效数据");
		var columns=new ArrayList<Column>();
		for (int i=0;i<names.size();i++) {
			Kind inferred=null;
			for (var row:rows) {
				var value=row.get(i);
				if (value.isEmpty()) continue;
				Kind found=kind(value);
				if (inferred==null) inferred=found;
				if (inferred!=found || inferred==Kind.TEXT) {
					inferred=Kind.TEXT;
					break;
				}
			}
			columns.add(new Column("col_"+(i+1),names.get(i),inferred==null?Kind.TEXT:inferred));
		}
		return new Parsed(new Snapshot(engine,sheetName,rows.size(),List.copyOf(columns)),rows,List.copyOf(numbers));
	}

	static Kind kind(String value) {
		if (NUMBER.matcher(value).matches()) return Kind.NUMBER;
		if (DAY.matcher(value).matches()) {
			try {
				if (LocalDate.parse(value).getYear()>0) return Kind.DATE;
			} catch (DateTimeParseException ignored) {
				// 非法日期保留原文，选为日期时报告错误。
			}
		}
		return Kind.TEXT;
	}

	private static String excelDate(java.time.LocalDateTime date) {
		return date.toLocalTime().equals(java.time.LocalTime.MIDNIGHT) ? date.toLocalDate().toString() : date.toString();
	}
}
