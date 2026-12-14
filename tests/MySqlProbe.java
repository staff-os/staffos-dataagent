package io.staffos.dataagent;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.ObjectMapper;

// 只连接验收容器的合成订单视图，使用与应用相同的注册表和只读查询代码。
public class MySqlProbe {
	public static void main(String[] args) {
		var origin = URI.create("http://fixture");
		var config = new DataSettings.Settings(DataSettings.Mode.STAFFOS, "jdbc:postgresql://unused/test", "unused", "unused",
			origin, origin, Path.of("unused"), null, null, null);
		var warehouse = new Warehouse(null, new ObjectMapper(), config, new StandardEnvironment());
		warehouse.use(1, "orders", "orders_v", table -> {
			var fields = table.fields();
			if (fields.size() != 3 || fields.stream().noneMatch(f -> f.key().equals("total") && f.role() == Warehouse.Role.MEASURE))
				throw new AssertionError();
			String sql = "SELECT SUM(" + table.quote("total") + ") FROM " + table.name() + " WHERE tenant_id=:tenant AND region=:region AND channel=:channel";
			Long total = table.jdbc().queryForObject(sql, Map.of("tenant", 1, "region", "east", "channel", "online"), Long.class);
			if (total == null || total != 42) throw new AssertionError();
			return total;
		});
		System.out.println("MySQL 8 JDBC OK");
	}
}
