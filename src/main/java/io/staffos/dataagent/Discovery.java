package io.staffos.dataagent;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Table;

// 样本只用于推荐，不以抽样唯一替代发布时的全量检查。
final class Discovery {
	record Match(String leftKey, String rightKey, int sampled, int hits, int duplicates, boolean sameName) {
	}

	static List<Match> find(Table a, Table b, Map<String,Object> params) {
		var left = candidates(a);
		var right = candidates(b);
		if (left.isEmpty() || right.isEmpty()) return List.of();
		var facts = sample(a, left, params);
		var dictionary = sample(b, right, params);
		var result = new ArrayList<Match>();
		for (int j = 0; j < right.size(); j++) {
			var values = new HashSet<String>();
			int duplicates = 0;
			for (var row : dictionary) if (row[j] != null && !values.add(row[j])) duplicates++;
			for (int i = 0; i < left.size(); i++) {
				Field l = left.get(i), r = right.get(j);
				if (!Federation.family(l.type()).equals(Federation.family(r.type()))) continue;
				int hits = 0;
				for (var row : facts) if (row[i] != null && values.contains(row[i])) hits++;
				boolean same = l.key().equalsIgnoreCase(r.key()) && !l.key().startsWith("col_");
				if (hits > 0 || same) result.add(new Match(l.key(), r.key(), facts.size(), hits, duplicates, same));
			}
		}
		return result.stream().sorted(Comparator.comparing((Match m) -> m.duplicates() > 0)
			.thenComparing(Match::hits, Comparator.reverseOrder()).thenComparing(Match::sameName, Comparator.reverseOrder())).limit(6).toList();
	}

	private static List<Field> candidates(Table t) {
		return t.fields().stream().filter(f -> !List.of("region", "channel").contains(f.key()) && !Federation.family(f.type()).isEmpty())
			.sorted(Comparator.comparing(f -> !f.key().endsWith("_id"))).limit(24).toList();
	}

	private static List<String[]> sample(Table t, List<Field> candidates, Map<String,Object> params) {
		String projection = candidates.stream().map(f -> t.quote(f.key())).collect(java.util.stream.Collectors.joining(","));
		return QueryControl.fetch(t.jdbc(), "SELECT " + projection + " FROM " + t.name() + " WHERE "
			+ ScopedView.scope("") + " LIMIT 1000", params, (rs, n) -> {
				var row = new String[candidates.size()];
				for (int i = 0; i < row.length; i++) {
					var value = rs.getString(i + 1);
					if (value == null || value.length() > 256) continue;
					row[i] = Federation.family(candidates.get(i).type()).equals("number")
						? new BigDecimal(value).stripTrailingZeros().toString() : value;
				}
				return row;
			});
	}
}
