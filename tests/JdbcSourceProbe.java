package io.staffos.dataagent;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.core.env.StandardEnvironment;

import tools.jackson.databind.ObjectMapper;

// 在独立接入库中验证连接检查、模型发布、受控预览和指标执行。
public class JdbcSourceProbe {
	public static void main(String[] args) {
		var origin = URI.create("http://fixture");
		var config = new DataSettings.Settings(DataSettings.Mode.STAFFOS, "jdbc:postgresql://unused/test", "unused", "unused",
			origin, origin, Path.of("unused"), null, null, null);
		var demo = new DataSettings.Settings(DataSettings.Mode.DEMO, null, null, null, null, null, null, null, null, null);
		var env = new StandardEnvironment();
		var mapper = new ObjectMapper();
		var meta = new Metadata(demo, env, mapper);
		try {
			var warehouse = new Warehouse(null, mapper, config, env, null, null);
			var datasets = new Datasets(meta, warehouse, Clock.systemUTC(), config, null, null);
			var semantics = new Semantics(meta, datasets);
			var explorer = new Explorer(datasets, semantics, null, new ResultCache());
			var permissions = Set.of("analytics:data:read", "analytics:data:manage", "analytics:data:publish",
				"analytics:metric:read", "analytics:metric:edit", "analytics:metric:publish", "analytics:explore:run", "analytics:data:preview", "analytics:data:profile");
			var editor = actor(1, permissions, true, Map.of());
			var reviewer = actor(2, permissions, true, Map.of());
			var fields = warehouse.use(1, "orders", "orders_v", Warehouse.Table::fields);
			var input = new Datasets.Source("订单连接", "orders", "合成样本", false);
			var source = (Metadata.Asset<?>) meta.atomic(() -> datasets.manage(editor, new Datasets.Command("source", null, 0, input, null, null)));
			var definition = new Datasets.Definition("订单样本", source.id(), "orders_v", fields, "一行是一笔订单");
			var draft = (Metadata.Asset<?>) meta.atomic(() -> datasets.manage(editor, new Datasets.Command("submit", null, 0, null, definition, null)));
			meta.atomic(() -> datasets.review(reviewer, new Datasets.Review("approve", draft.id(), draft.revision(), null)));
			var spec = new Semantics.Spec("订单总额", List.of(), "本期订单", "元", draft.id(), 1, Semantics.Op.SUM,
				"total", null, null, null, null);
			var metric = meta.atomic(() -> semantics.edit(editor, new Semantics.Edit(null, 0, "submit", spec, null)));
			meta.atomic(() -> semantics.review(reviewer, new Semantics.Review(metric.id(), 1, true, "合成样本对账")));
			var reader = actor(3, permissions, false, Map.of(draft.id() + "@1", List.of("total", "region", "posted_day")));
			var preview = datasets.preview(reader, draft.id(), 1);
			if (preview.rows().size() != 2 || preview.rows().stream().anyMatch(r -> r.containsKey("channel") || !"east".equals(r.get("region"))))
				throw new AssertionError("行列范围错误");
			if (datasets.profile(reader, draft.id(), 1).rows() != 2) throw new AssertionError("字段统计范围错误");
			var query = new Explorer.Query(metric.id() + "@1", List.of("region"), Map.of(), "posted_day",
				LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 14), Explorer.Compare.PREVIOUS);
			var result = explorer.run(reader, query);
			if (result.total().value().intValueExact() != 42 || result.total().prior().intValueExact() != 20 || result.rows().size() != 1)
				throw new AssertionError("指标及两期对账错误");
			System.out.println(args[0] + " 单表模型、权限和聚合验证通过");
		} finally {
			meta.close();
		}
	}

	private static StaffAccess.Actor actor(long uid, Set<String> permissions, boolean steward, Map<String, List<String>> fields) {
		var scope = new SalesScope(1, uid, List.of("east"), List.of("online"), List.of(SalesPlan.Metric.NET),
			List.of(SalesPlan.Dimension.REGION), true, true, true);
		return new StaffAccess.Actor(scope, null, permissions, List.of(), steward, fields);
	}
}
