package io.staffos.dataagent;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

import io.staffos.dataagent.Explorer.Item;
import io.staffos.dataagent.Explorer.Result;
import io.staffos.dataagent.Semantics.Op;
import io.staffos.dataagent.Semantics.Release;
import io.staffos.dataagent.Semantics.Spec;
import io.staffos.dataagent.StaffAccess.Actor;

/** 不保存草稿。基线、目标和有效值计数在同一条查询复核，先按当前账号执行行列限制。 */
@Service
class MetricFilterTrials {
	record Input(String dataset, int version, Op op, String field, MetricFilters.Conditions conditions,
			String group, String time, LocalDate start, LocalDate end) {}
	record Row(List<String> labels, String before, String after, String delta, String valid, String hits) {}
	record Report(Row total, List<Row> groups, List<String> blockHits, String batch) {}

	private final Explorer explorer;
	private final Semantics semantics;

	MetricFilterTrials(Explorer explorer, Semantics semantics) {
		this.explorer = explorer;
		this.semantics = semantics;
	}

	Report preview(Actor actor, Input input) {
		actor.require("data:read");
		actor.require("metric:read");
		actor.require("metric:trial");
		actor.require("explore:run");
		if (!actor.scope().canQuery()) throw SalesScope.denied();
		if (input.op()==null || input.op().composite() || input.conditions()==null) throw SalesPlan.invalid();
		var tree = new LinkedHashMap<String,Release>();
		var filtered = add(tree,input,"filtered",input.op(),input.conditions());
		var check = new Semantics.Edit(null,0,"diagnose",filtered.spec(),null);
		semantics.inspect(actor,check);
		var total = add(tree,input,"baseline",input.op(),null);
		var hits = add(tree,input,"hits",Op.COUNT,input.conditions());
		var valid = add(tree,input,"valid",Op.COUNT,null);
		var blocks = input.conditions().blocks().stream().map(b -> add(tree,input,"block"+tree.size(),
			Op.COUNT,new MetricFilters.Conditions(RowFilters.Mode.ALL,List.of(b)))).toList();
		var query = new Explorer.Query(filtered.key(),input.group()==null ? List.of() : List.of(input.group()),Map.of(),
			input.time(),input.start(),input.end(),Explorer.Compare.NONE);
		var results = explorer.filterTrial(actor,query,filtered,tree);
		var current = results.get(filtered.key());
		var baseline = results.get(total.key());
		var all = results.get(valid.key());
		var matched = results.get(hits.key());
		var byName = index(baseline);
		var allByName = index(all);
		var hitsByName = index(matched);
		var groups = current.rows().stream().map(row -> line(row,byName.get(row.labels()),allByName.get(row.labels()),
			hitsByName.get(row.labels()))).toList();
		return new Report(line(current.total(),baseline.total(),all.total(),matched.total()),groups,
			blocks.stream().map(b -> amount(results.get(b.key()).total().value())).toList(),current.batch());
	}

	private static Release add(Map<String,Release> tree, Input in, String code, Op op, MetricFilters.Conditions conditions) {
		var spec = new Spec("临时筛选试算",List.of(),"仅用于核对当前选择","数值",in.dataset(),in.version(),
			op,in.field(),null,null,null,null,conditions);
		var release = new Release(code,0,spec,0,0,"");
		tree.put(release.key(),release);
		return release;
	}

	private static Map<List<String>,Item> index(Result result) {
		return result.rows().stream().collect(Collectors.toMap(Item::labels,row -> row));
	}

	private static Row line(Item row, Item before, Item all, Item matched) {
		var a = before.value();
		var b = row.value();
		return new Row(row.labels(),amount(a),amount(b),a==null || b==null ? null : amount(b.subtract(a)),
			amount(all.value()),amount(matched.value()));
	}

	private static String amount(BigDecimal value) {
		return value==null ? null : value.stripTrailingZeros().toPlainString();
	}
}
