package io.staffos.dataagent;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import io.staffos.dataagent.Warehouse.ConnectionSpec;
import io.staffos.dataagent.Warehouse.Engine;

@Component
final class ExternalPools {
	private static final int MAX_POOLS = 16;
	private static final int CAPACITY = 4;
	private final Map<ConnectionSpec, Entry> pools = new LinkedHashMap<>(16, .75f, true);

	record Stats(int active, int idle, int waiting, int capacity) {}
	private static final class Entry {
		final HikariDataSource pool;
		long touched;
		int borrowers;
		boolean retired;
		Entry(HikariDataSource pool) { this.pool = pool; }
	}

	static boolean supports(Engine engine) {
		return engine == Engine.POSTGRESQL || engine == Engine.MYSQL;
	}

	// 完整配置包含租户、授权视图和凭据。轮换后不再借用旧连接，不把配置输出到日志或接口。
	private synchronized Entry reserve(ConnectionSpec spec, Properties props) {
		var entry = pools.get(spec);
		if (entry == null) {
			var iterator = pools.entrySet().iterator();
			while (iterator.hasNext()) {
				var candidate = iterator.next();
				var old = candidate.getKey();
				if (candidate.getValue().borrowers == 0 && (pools.size() >= MAX_POOLS
						|| old.tenant() == spec.tenant() && old.key().equals(spec.key()))) {
					iterator.remove();
					candidate.getValue().pool.close();
				}
			}
			if (pools.size() >= MAX_POOLS) throw new Warehouse.ConnectionUnavailable();
			var config = new HikariConfig();
			config.setJdbcUrl(spec.url());
			config.setUsername(spec.username());
			config.setPassword(spec.password());
			var options = (Properties) props.clone();
			options.remove("user");
			options.remove("password");
			config.setDataSourceProperties(options);
			config.setReadOnly(true);
			config.setMinimumIdle(0);
			config.setMaximumPoolSize(CAPACITY);
			config.setIdleTimeout(60000);
			config.setConnectionTimeout(5000);
			config.setValidationTimeout(2000);
			config.setInitializationFailTimeout(-1);
			entry = new Entry(new HikariDataSource(config));
			pools.put(spec, entry);
		}
		entry.borrowers++;
		return entry;
	}

	interface Work<T> { T run(Connection connection) throws SQLException; }

	<T> T use(ConnectionSpec spec, Properties props, Work<T> work) throws SQLException {
		var entry = reserve(spec, props);
		try {
			Connection connection;
			try {
				connection = entry.pool.getConnection();
			} catch (SQLException e) {
				throw new Warehouse.ConnectionUnavailable(e);
			}
			try (connection) {
				return work.run(connection);
			}
		} finally {
			synchronized (this) {
				entry.borrowers--;
				if (entry.retired && entry.borrowers == 0) entry.pool.close();
				entry.touched = System.nanoTime();
			}
		}
	}

	synchronized void retire(long tenant, String key) {
		pools.entrySet().removeIf(row -> {
			if (row.getKey().tenant() != tenant || !row.getKey().key().equals(key)) return false;
			var entry = row.getValue();
			if (entry.borrowers == 0) entry.pool.close();
			else entry.retired = true;
			return true;
		});
	}

	synchronized Stats stats(ConnectionSpec spec) {
		var entry = pools.get(spec);
		if (entry == null) return new Stats(0, 0, 0, CAPACITY);
		var bean = entry.pool.getHikariPoolMXBean();
		return new Stats(bean.getActiveConnections(), bean.getIdleConnections(), bean.getThreadsAwaitingConnection(), CAPACITY);
	}

	@Scheduled(fixedDelay = 60000)
	synchronized void expire() {
		pools.values().removeIf(entry -> {
			if (entry.borrowers > 0 || System.nanoTime() - entry.touched < TimeUnit.MINUTES.toNanos(5)) return false;
			entry.pool.close();
			return true;
		});
	}

	@PreDestroy
	synchronized void shutdown() {
		pools.values().forEach(e -> e.pool.close());
		pools.clear();
	}
}
