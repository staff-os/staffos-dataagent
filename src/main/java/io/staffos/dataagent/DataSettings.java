package io.staffos.dataagent;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.ZoneId;
import java.util.Objects;

import org.flywaydb.core.Flyway;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.servlet.config.annotation.PathMatchConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DataSettings.Settings.class)
class DataSettings {
	enum Mode {
		DEMO, STAFFOS
	}

	@ConfigurationProperties("dataagent")
	record Settings(Mode mode, String url, String username, String password, URI gateway, URI origin, Path policy, URI endpoint, String model, String key) {
		Settings {
			Objects.requireNonNull(mode);
			if (mode == Mode.STAFFOS) {
				require(url != null && url.startsWith("jdbc:postgresql://") && present(username) && present(password), "请配置 PostgreSQL 只读账号");
				require(validBase(gateway) && validBase(origin) && policy != null, "请配置 StaffOS 网关、门户来源及授权文件");
			} else {
				require(!present(url) && gateway == null && policy == null, "外部数据和平台配置只能用于 staffos 模式");
			}
			if (endpoint != null || present(model) || present(key)) {
				require(validHttp(endpoint) && present(model), "请配置完整模型地址和名称");
			}
		}

		private static boolean validBase(URI uri) {
			return validHttp(uri) && uri.getPath().isEmpty();
		}

		private static boolean validHttp(URI uri) {
			return uri != null && uri.getHost() != null && ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
				&& uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null;
		}

		private static boolean present(String value) {
			return value != null && !value.isBlank();
		}

		private static void require(boolean ok, String message) {
			if (!ok) {
				throw new IllegalArgumentException(message);
			}
		}

		boolean demo() {
			return mode == Mode.DEMO;
		}

		@Override
		public String toString() {
			return "DataAgent[" + mode + "]";
		}
	}

	@Bean
	WebMvcConfigurer routing(Settings settings) {
		return new WebMvcConfigurer() {
			@Override
			public void configurePathMatch(PathMatchConfigurer routes) {
				if (settings.demo()) routes.addPathPrefix("/api/analytics", type -> type == SalesController.class || type == DataController.class || type == MetricController.class || type == DialogController.class || type == BoardController.class || type == SpaceController.class || type == ReportController.class);
			}
		};
	}

	@Bean
	Clock businessClock() {
		return Clock.system(ZoneId.of("Asia/Shanghai"));
	}

	@Bean
	HikariDataSource dataSource(Settings config) {
		HikariConfig pool = new HikariConfig();
		pool.setMaximumPoolSize(6);
		pool.setConnectionTimeout(4000);
		if (config.demo()) {
			pool.setJdbcUrl("jdbc:h2:mem:dataagent;MODE=PostgreSQL");
			HikariDataSource demo = new HikariDataSource(pool);
			// 迁移只在明确创建的内存库上执行，外部视图库永远不跑脚本。
			Flyway.configure().dataSource(demo).load().migrate();
			return demo;
		}
		pool.setJdbcUrl(config.url());
		pool.setUsername(config.username());
		pool.setPassword(config.password());
		pool.setReadOnly(true);
		pool.addDataSourceProperty("readOnlyMode", "always");
		pool.addDataSourceProperty("connectTimeout", "4");
		pool.addDataSourceProperty("socketTimeout", "18");
		return new HikariDataSource(pool);
	}

	@Bean
	NamedParameterJdbcTemplate ledger(HikariDataSource source) {
		JdbcTemplate jdbc = new JdbcTemplate(source);
		jdbc.setQueryTimeout(15);
		return new NamedParameterJdbcTemplate(jdbc);
	}
}
