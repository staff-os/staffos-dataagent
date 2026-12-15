package io.staffos.dataagent;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.Types;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

import tools.jackson.databind.json.JsonMapper;

/** 仅供无网络的恢复演练容器使用。只读核对上传库，既不启动 Web 服务也不输出样本值。 */
final class FileRecovery {
	record Column(String key, FileSources.Kind kind) {}
	record Entry(long tenant, String id, int rows, List<Column> columns, String checksum) {}

	static void verify(Path root, InputStream input) throws Exception {
		var seen = new HashSet<String>();
		long rows = 0;
		var mapper = JsonMapper.builder().build();
		try (var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
			for (String line; (line = reader.readLine()) != null;) {
				var entry = mapper.readValue(line, Entry.class);
				check(entry.id().matches("upload_[a-f0-9]{32}") && seen.add(entry.id()));
				check(entry.rows() >= 1 && entry.rows() <= 10000 && !entry.columns().isEmpty() && entry.columns().size() <= 48);
				var path = root.resolve(entry.id() + ".mv.db");
				check(Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS));
				if (entry.checksum() != null) check(entry.checksum().equals(FileSources.checksum(path)));
				verifyTable(root.resolve(entry.id()), entry);
				rows += entry.rows();
			}
		}
		try (var paths = Files.list(root)) {
			check(paths.count() == seen.size());
		}
		System.out.println("上传文件验证通过，" + seen.size() + " 个快照，" + rows + " 行");
	}

	private static void verifyTable(Path path, Entry entry) throws Exception {
		String url = "jdbc:h2:file:" + path.toAbsolutePath() + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r;TRACE_LEVEL_FILE=0";
		try (var conn = DriverManager.getConnection(url, "sa", "");
			 var query = conn.createStatement()) {
			query.setQueryTimeout(15);
			try (var data = query.executeQuery("SELECT * FROM imported WHERE 1=0")) {
				var md = data.getMetaData();
				check(md.getColumnCount() == entry.columns().size() + 3);
				check(md.getColumnName(1).equalsIgnoreCase("tenant_id") && md.getColumnType(1) == Types.BIGINT);
				check(md.getColumnName(2).equalsIgnoreCase("region") && md.getColumnType(2) == Types.VARCHAR);
				check(md.getColumnName(3).equalsIgnoreCase("channel") && md.getColumnType(3) == Types.VARCHAR);
				for (int i = 0; i < entry.columns().size(); i++) {
					var field = entry.columns().get(i);
					int position = i + 4;
					check(field.key().matches("col_([1-9]|[1-3][0-9]|4[0-8])") && field.key().equals(md.getColumnName(position).toLowerCase(Locale.ROOT)));
					check(switch (field.kind()) {
						case NUMBER -> (md.getColumnType(position) == Types.DECIMAL || md.getColumnType(position) == Types.NUMERIC)
							&& md.getPrecision(position) == 38 && md.getScale(position) == 10;
						case DATE -> md.getColumnType(position) == Types.DATE;
						case TEXT -> md.getColumnType(position) == Types.VARCHAR && md.getPrecision(position) == 512;
					});
				}
			}
			// 逐行读取所有列，发现行页损坏和跨租户混入。每个文件只允许一个区域和渠道。
			try (var data = query.executeQuery("SELECT * FROM imported")) {
				int count = 0;
				String region = null, channel = null;
				while (data.next()) {
					check(++count <= entry.rows() && data.getLong(1) == entry.tenant() && !data.wasNull());
					if (count == 1) {
						region = data.getString(2);
						channel = data.getString(3);
						check(region != null && !region.isBlank() && channel != null && !channel.isBlank());
					}
					check(region.equals(data.getString(2)) && channel.equals(data.getString(3)));
					for (int i = 0; i < entry.columns().size(); i++) data.getObject(i + 4);
				}
				check(count == entry.rows());
			}
		}
	}

	private static void check(boolean valid) {
		if (!valid) throw new IllegalStateException("上传文件与恢复的目录不一致");
	}

	private FileRecovery() {}
}
