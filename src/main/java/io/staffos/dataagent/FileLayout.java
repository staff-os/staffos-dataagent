package io.staffos.dataagent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

import io.staffos.dataagent.FileSources.Column;
import io.staffos.dataagent.FileSources.Kind;
import io.staffos.dataagent.FileSources.Parsed;
import io.staffos.dataagent.FileSources.Snapshot;
import io.staffos.dataagent.FileTableReader.Issue;

/** 校验全部数据。样本只用于展示，决定是否允许保存时不依赖前几行。 */
final class FileLayout {
	record Choice(String key, String name, Kind kind, Boolean include) {}
	record Counts(int blanks, int numbers, int dates, int text) {}
	record Profile(String original, Kind inferred, Choice choice, Counts counts, int incompatible) {}
	record Sample(int row, List<String> cells) {}
	record Check(List<Profile> columns, List<Issue> issues, int errors) {
		List<Choice> choices() { return columns.stream().map(Profile::choice).toList(); }
	}

	static List<Sample> samples(Parsed source) {
		var result = new ArrayList<Sample>();
		for (int i = 0; i < Math.min(5, source.rows().size()); i++) {
			var fields = source.rows().get(i).stream().map(s -> s.codePointCount(0, s.length()) > 80
				? s.substring(0, s.offsetByCodePoints(0, 80)) + "…" : s).toList();
			result.add(new Sample(source.numbers().get(i), fields));
		}
		return result;
	}

	static Check check(Parsed source, int header, Choice[] provided, boolean profile) {
		var raw = source.snapshot().columns();
		if (provided != null && provided.length != raw.size()) throw SalesPlan.invalid();
		var columns = new ArrayList<Profile>();
		var issues = new ArrayList<Issue>();
		var titles = new HashSet<String>();
		int kept = 0, errors = 0;
		for (int i = 0; i < raw.size(); i++) {
			var field = raw.get(i);
			var choice = provided == null ? new Choice(field.key(), field.label(), field.kind(), true) : provided[i];
			if (choice == null || !field.key().equals(choice.key()) || choice.kind() == null || choice.include() == null
				|| choice.name() == null || choice.name().length() > 128) throw SalesPlan.invalid();
			if (choice.include()) {
				kept++;
				if (!FileTableReader.title(choice.name()) || !titles.add(choice.name().toLowerCase(Locale.ROOT))) {
					if (issues.size() < 20) issues.add(new Issue(header, i + 1, "名称为空、过长、重复或使用了保留名称"));
					errors++;
				}
			}
			int blanks = 0, numbers = 0, dates = 0, text = 0, incompatible = 0;
			for (int r = 0; r < source.rows().size(); r++) {
				String value = source.rows().get(r).get(i);
				if (value.isEmpty()) {
					blanks++;
					continue;
				}
				var kind = FileTableReader.kind(value);
				switch (kind) {
					case NUMBER -> numbers++;
					case DATE -> dates++;
					case TEXT -> text++;
				}
				if (choice.include() && choice.kind() != Kind.TEXT && kind != choice.kind()) {
					incompatible++;
					if (issues.size() < 20) issues.add(new Issue(source.numbers().get(r), i + 1, choice.kind() == Kind.DATE
						? "请使用有效的 yyyy-MM-dd 日期" : "请使用十进制数，最多 28 位整数、10 位小数，不含前导零"));
				}
			}
			errors += incompatible;
			columns.add(new Profile(field.label(), field.kind(), choice, profile ? new Counts(blanks, numbers, dates, text) : null, incompatible));
		}
		if (kept == 0) {
			issues.add(new Issue(header, 0, "至少保留一个字段"));
			errors++;
		}
		return new Check(columns, issues, errors);
	}

	static Parsed project(Parsed source, Check check) {
		if (check.errors() != 0) throw SalesPlan.invalid();
		var columns = new ArrayList<Column>();
		var indices = new ArrayList<Integer>();
		for (int i = 0; i < check.columns().size(); i++) {
			var choice = check.columns().get(i).choice();
			if (choice.include()) {
				// 内部标识取自解析器，业务名称永不拼入 SQL。
				columns.add(new Column(source.snapshot().columns().get(i).key(), choice.name(), choice.kind()));
				indices.add(i);
			}
		}
		var original = source.snapshot();
		var selected = new Snapshot(original.engine(), original.sheet(), original.rows(), List.copyOf(columns));
		if (columns.size() == original.columns().size()) return new Parsed(selected, source.rows(), source.numbers());
		var rows = source.rows().stream().map(row -> indices.stream().map(row::get).toList()).toList();
		return new Parsed(selected, rows, source.numbers());
	}

	private FileLayout() {}
}
