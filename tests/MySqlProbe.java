package io.staffos.dataagent;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.ObjectMapper;

// 只连接验收容器的合成订单视图，使用与应用相同的注册表和只读查询代码。
public class MySqlProbe {
	public static void main(String[] args) {
		var origin = URI.create("http://fixture");
		var config = new DataSettings.Settings(DataSettings.Mode.STAFFOS, "jdbc:postgresql://unused/test", "unused", "unused",
			origin, origin, Path.of("unused"), null, null, null);
		var warehouse = new Warehouse(null, new ObjectMapper(), config, new StandardEnvironment(), null, null);
		warehouse.use(1, "orders", "orders_v", table -> {
			var fields = table.fields();
			if (fields.size() != 3 || fields.stream().noneMatch(f -> f.key().equals("total") && f.role() == Warehouse.Role.MEASURE))
				throw new AssertionError();
			String sql = "SELECT SUM(" + table.quote("total") + ") FROM " + table.name() + " WHERE tenant_id=:tenant AND region=:region AND channel=:channel";
			Long total = table.jdbc().queryForObject(sql, Map.of("tenant", 1, "region", "east", "channel", "online"), Long.class);
			if (total == null || total != 42) throw new AssertionError();
			return total;
		});
		var env = new StandardEnvironment();
		var mapper = new ObjectMapper();
		var demo = new DataSettings.Settings(DataSettings.Mode.DEMO, null, null, null, null, null, null, null, null, null);
		var meta = new Metadata(demo, env, mapper);
		try {
			var datasets = new Datasets(meta, warehouse, Clock.systemUTC(), config, null, null);
			var editor = actor(1, Set.of("analytics:data:manage"), true, Map.of());
			var reviewer = actor(2, Set.of("analytics:data:publish"), true, Map.of());
			var input = new Datasets.Source("订单连接", "orders", "合成样本", false);
			var source = (Metadata.Asset<?>) meta.atomic(() -> datasets.manage(editor, new Datasets.Command("source", null, 0, input, null, null)));
			var fields = warehouse.use(1, "orders", "orders_v", Warehouse.Table::fields);
			var definition = new Datasets.Definition("订单样本", source.id(), "orders_v", fields, "一行是一笔订单");
			var draft = (Metadata.Asset<?>) meta.atomic(() -> datasets.manage(editor, new Datasets.Command("submit", null, 0, null, definition, null)));
			meta.atomic(() -> datasets.review(reviewer, new Datasets.Review("approve", draft.id(), draft.revision(), null)));
			var reader = actor(3, Set.of("analytics:data:preview"), false, Map.of(draft.id() + "@1", List.of("total")));
			var preview = datasets.preview(reader, draft.id(), 1);
			if (!preview.rows().equals(List.of(Map.of("total", "42")))) throw new AssertionError("MySQL 模型行列范围错误");
		} finally {
			meta.close();
		}
		System.out.println("MySQL 8 JDBC 与单表模型授权通过");
	}

	private static StaffAccess.Actor actor(long uid, Set<String> permissions, boolean steward, Map<String, List<String>> fields) {
		var scope = new SalesScope(1, uid, List.of("east"), List.of("online"), List.of(SalesPlan.Metric.NET),
			List.of(SalesPlan.Dimension.REGION), true, true, true);
		return new StaffAccess.Actor(scope, null, permissions, List.of(), steward, fields);
	}
}
