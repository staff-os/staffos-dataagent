package io.staffos.dataagent;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.DataSettings.Settings;
import tools.jackson.databind.ObjectMapper;

@Component
class Warehouse {
	enum Engine {
		POSTGRESQL("jdbc:postgresql://", "\""), MYSQL("jdbc:mysql://", "`"),
		HIVE("jdbc:hive2://", "`"), CLICKHOUSE("jdbc:clickhouse:", "`"),
		H2(null, ""), EXCEL(null, ""), CSV(null, "");

		final String prefix;
		private final String delimiter;

		Engine(String prefix, String delimiter) {
			this.prefix = prefix;
			this.delimiter = delimiter;
		}

		String quote(String key) {
			if (!identifier(key)) throw SalesPlan.invalid();
			return delimiter + key + delimiter;
		}

		boolean file() {
			return this == EXCEL || this == CSV;
		}

		boolean validUrl(String url) {
			if (prefix == null || url == null || !url.startsWith(prefix)) return false;
			String address = url.substring(prefix.length());
			return switch (this) {
				case HIVE -> !address.isEmpty() && !address.startsWith("/") && !url.toLowerCase(java.util.Locale.ROOT).contains("initfile");
				case CLICKHOUSE -> address.matches("(?:https?:)?//[^/\\s]+(?:/[^\\s]*)?");
				default -> !address.isEmpty() && !address.startsWith("/");
			};
		}
	}

	enum Role {
		DIMENSION, MEASURE, TIME, ID
	}

	static final class ConnectionUnavailable extends ResponseStatusException {
		ConnectionUnavailable() {
			super(HttpStatus.SERVICE_UNAVAILABLE);
		}

		ConnectionUnavailable(SQLException cause) {
			super(HttpStatus.SERVICE_UNAVAILABLE, null, cause);
		}
	}

	record Field(String key, String name, Role role, String type, String description) {
		Field(String key, String name, Role role, String type) {
			this(key, name, role, type, null);
		}
	}

	record Binding(long tenant, String key, Engine engine, String schema, List<String> views) {
	}

	record ConnectionSpec(long tenant,String key,Engine engine,String schema,List<String> views,String url,String username,String password){
        Binding binding(){return new Binding(tenant,key,engine,schema,views);}
        @Override public String toString(){return key;}
    }

	record Table(NamedParameterJdbcTemplate jdbc,String name,Engine engine) {
        String quote(String key){return engine.quote(key);}
        List<Field> fields(){
            return jdbc.query("SELECT * FROM "+name+" WHERE 1=0",Map.of(),rs->{
                var fields=new ArrayList<Field>();
                var md=rs.getMetaData();
                boolean tenant = false, region = false, channel = false;
                for(int i=1;i<=md.getColumnCount();i++){
                    String key=md.getColumnLabel(i);
                    if (key != null && engine == Engine.HIVE) key = key.substring(key.lastIndexOf('.') + 1);
                    if(!identifier(key)) continue;
                    if(engine==Engine.H2) key=key.toLowerCase(java.util.Locale.ROOT);
                    int jdbcType = md.getColumnType(i);
                    Role role=switch(jdbcType){
                        case Types.DATE,Types.TIMESTAMP,Types.TIMESTAMP_WITH_TIMEZONE -> Role.TIME;
                        case Types.TINYINT,Types.SMALLINT,Types.INTEGER,Types.BIGINT,Types.DECIMAL,Types.FLOAT,Types.NUMERIC,Types.DOUBLE,Types.REAL -> Role.MEASURE;
                        case Types.CHAR,Types.VARCHAR,Types.NVARCHAR,Types.LONGVARCHAR -> Role.DIMENSION;
                        default -> null;
                    };
                    if ("tenant_id".equals(key))
                        tenant = jdbcType == Types.SMALLINT || jdbcType == Types.INTEGER || jdbcType == Types.BIGINT;
                    if ("region".equals(key)) region = role == Role.DIMENSION;
                    if ("channel".equals(key)) channel = role == Role.DIMENSION;
                    if(role==null) continue;
                    if(key.endsWith("_id")) role=Role.ID;
                    fields.add(new Field(key,LABELS.getOrDefault(key,key),role,md.getColumnTypeName(i)));
                }
                if (!tenant || !region || !channel) throw SalesPlan.invalid();
                return fields.stream().filter(f->!List.of("tenant_id","batch_id").contains(f.key())).toList();
            });
        }
    }

	private static final Map<String, String> LABELS = Map.of("posted_day", "入账日期", "region", "区域", "channel", "渠道", "amount_cents", "金额（分）", "kind", "收退款类型",
		"state", "入账状态");
	private final NamedParameterJdbcTemplate ledger;
	private final ObjectMapper mapper;
	private final Settings config;
	private final Path registry;
	private final FileSources files;
	private final DirectConnections direct;
	private final ExternalPools pools;

	Warehouse(NamedParameterJdbcTemplate ledger, ObjectMapper mapper, Settings config, Environment env, FileSources files, DirectConnections direct, ExternalPools pools) {
		this.pools = pools;
		this.ledger = ledger;
		this.mapper = mapper;
		this.config = config;
		this.files = files;
		this.direct = direct;
		String path = env.getProperty("dataagent.connections");
		registry = path == null ? null : Path.of(path);
		if (config.demo() && registry != null) throw new IllegalArgumentException("演示环境不接入外部连接");
	}

	static boolean identifier(String value) {
		return value != null && value.matches("[a-zA-Z_][a-zA-Z0-9_]{0,62}");
	}

	private List<ConnectionSpec> connections(long tenant) {
		if (registry == null) return List.of();
		try {
			var list = java.util.Arrays.stream(mapper.readValue(registry.toFile(), ConnectionSpec[].class)).filter(c -> c.tenant() == tenant).toList();
			if (list.stream().map(ConnectionSpec::key).distinct().count() != list.size()) throw new IllegalArgumentException();
			for (var c : list) {
				if (!identifier(c.key()) || "ledger".equals(c.key()) || c.key().startsWith(FileSources.PREFIX)
					|| DirectConnections.isBinding(c.key()) || !identifier(c.schema())
					|| c.engine() == null || !c.engine().validUrl(c.url()) || c.views() == null || c.views().isEmpty()
					|| !c.views().stream().allMatch(Warehouse::identifier)) throw new IllegalArgumentException();
			}
			return list;
		} catch (RuntimeException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
	}

	List<ConnectionSpec> registry(long tenant) {
		return connections(tenant);
	}

	List<Binding> bindings(long tenant) {
		var list = new ArrayList<Binding>();
		list.add(new Binding(tenant, "ledger", config.demo() ? Engine.H2 : Engine.POSTGRESQL, "", List.of("sales_event_v")));
		for (var spec : connections(tenant))
			list.add(spec.binding());
		if (direct != null) list.addAll(direct.bindings(tenant));
		if (files != null) list.addAll(files.bindings(tenant));
		return list;
	}

	// 连接地址、凭据和可查询视图只从受控配置读取，不能由请求构造。
	<T> T use(long tenant, String binding, String view, Function<Table, T> action) {
		if ("ledger".equals(binding)) {
			if (!"sales_event_v".equals(view)) throw SalesScope.denied();
			return action.apply(new Table(ledger, view, config.demo() ? Engine.H2 : Engine.POSTGRESQL));
		}
		if (FileSources.isBinding(binding) && files != null) return files.use(tenant, binding, view, action);
		var c = connection(tenant, binding, view);
		return external(c, false, jdbc -> action.apply(table(c, jdbc, view)));
	}

	<T> T join(long tenant, String binding, String mainView, String relatedView, BiFunction<Table, Table, T> action) {
		var c = connection(tenant, binding, mainView);
		if (!c.views().contains(relatedView)) throw SalesScope.denied();
		return external(c, true, jdbc -> action.apply(table(c, jdbc, mainView), table(c, jdbc, relatedView)));
	}

	record Input(String binding, String view) {}

	// 先按连接键排序，再为每个连接借一个只读会话。表顺序仍由已校验的模型决定。
	// 同一个凭据在本次调用结束后归还。不在请求、租户或不同连接键间共享事务。
	<T> T together(long tenant, List<Input> requested, Function<List<Table>,T> action) {
		if (requested.isEmpty() || requested.size()>5) throw SalesPlan.invalid();
		var bindings = requested.stream().map(Input::binding).distinct().sorted().toList();
		return borrow(tenant,requested,bindings,new java.util.HashMap<>(),action);
	}

	private <T> T borrow(long tenant, List<Input> requested, List<String> bindings, Map<Input,Table> opened,
			Function<List<Table>,T> action) {
		QueryControl.checkpoint();
		if (bindings.isEmpty()) return action.apply(requested.stream().map(opened::get).toList());
		String binding = bindings.get(0);
		var group = requested.stream().filter(input->binding.equals(input.binding())).distinct().toList();
		var rest = bindings.subList(1,bindings.size());
		if ("ledger".equals(binding)) throw SalesPlan.invalid();
		if (FileSources.isBinding(binding)) {
			if (group.size()!=1 || files==null) throw SalesScope.denied();
			var entry = group.get(0);
			return files.use(tenant,binding,entry.view(),table->{
				opened.put(entry,table);
				return borrow(tenant,requested,rest,opened,action);
			});
		}
		var spec = connection(tenant,binding,group.get(0).view());
		if (group.stream().anyMatch(entry->!spec.views().contains(entry.view()))) throw SalesScope.denied();
		return external(spec,true,jdbc->{
			for (var entry : group) opened.put(entry,table(spec,jdbc,entry.view()));
			return borrow(tenant,requested,rest,opened,action);
		});
	}

	private ConnectionSpec connection(long tenant, String binding, String view) {
		if (DirectConnections.isBinding(binding) && direct != null) {
			var spec = direct.connection(tenant, binding);
			if (!spec.views().contains(view)) throw SalesScope.denied();
			return spec;
		}
		return connections(tenant).stream().filter(entry -> entry.key().equals(binding) && entry.views().contains(view)).findFirst()
			.orElseThrow(SalesScope::denied);
	}

	void probe(ConnectionSpec spec) {
		external(spec, false, false, jdbc -> {
			jdbc.queryForObject("SELECT 1", Map.of(), Integer.class);
			for (String view : spec.views()) table(spec, jdbc, view).fields();
			return null;
		});
	}

	private static Table table(ConnectionSpec spec, NamedParameterJdbcTemplate jdbc, String view) {
		return new Table(jdbc, spec.engine().quote(spec.schema()) + "." + spec.engine().quote(view), spec.engine());
	}

	private <T> T external(ConnectionSpec c, boolean joined, Function<NamedParameterJdbcTemplate, T> action) {
		return external(c, joined, true, action);
	}

	ExternalPools.Stats stats(long tenant, String binding) {
		if ("ledger".equals(binding) || FileSources.isBinding(binding)) return null;
		var spec = DirectConnections.isBinding(binding) ? direct.connection(tenant, binding)
			: connections(tenant).stream().filter(s -> binding.equals(s.key())).findFirst().orElse(null);
		return spec != null && ExternalPools.supports(spec.engine()) ? pools.stats(spec) : null;
	}

	private <T> T external(ConnectionSpec c, boolean joined, boolean reusable, Function<NamedParameterJdbcTemplate, T> action) {
		ExternalPools.Work<T> work = conn -> {
			var jdbc = new JdbcTemplate(new SingleConnectionDataSource(conn, true));
			if (c.engine() != Engine.CLICKHOUSE) jdbc.setQueryTimeout(15);
			var named = new NamedParameterJdbcTemplate(jdbc);
			if (!joined || c.engine() != Engine.POSTGRESQL && c.engine() != Engine.MYSQL) return action.apply(named);
			// 校验键和读数使用同一个只读快照，避免两次查询之间的变更影响结果。
			conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
			conn.setAutoCommit(false);
			try {
				return action.apply(named);
			} finally {
				conn.rollback();
			}
		};
		try {
			var props = properties(c);
			if (reusable && ExternalPools.supports(c.engine())) return pools.use(c, props, work);
			try (var conn = connect(c, props)) {
				return work.run(conn);
			}
		} catch (SQLException | DataAccessException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, null, e);
		}
	}

	private Properties properties(ConnectionSpec spec) {
		var props = new Properties();
		props.setProperty("user", spec.username());
		props.setProperty("password", spec.password());
		switch (spec.engine()) {
			case MYSQL -> {
				props.setProperty("connectTimeout", "4000");
				props.setProperty("socketTimeout", "18000");
			}
			case POSTGRESQL -> {
				props.setProperty("connectTimeout", "4");
				props.setProperty("socketTimeout", "18");
				props.setProperty("readOnlyMode", "always");
			}
			case CLICKHOUSE -> {
				props.setProperty("connection_timeout", "4000");
				props.setProperty("socket_timeout", "18000");
			}
			default -> { }
		}
		return props;
	}

	private Connection connect(ConnectionSpec spec, Properties props) {
		try {
			var conn = DriverManager.getConnection(spec.url(), props);
			if (spec.engine() == Engine.HIVE || spec.engine() == Engine.CLICKHOUSE) return conn;
			try {
				conn.setReadOnly(true);
				return conn;
			} catch (SQLException e) {
				conn.close();
				throw e;
			}
		} catch (SQLException e) {
			throw new ConnectionUnavailable(e);
		}
	}
}
