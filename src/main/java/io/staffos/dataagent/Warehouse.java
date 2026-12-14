package io.staffos.dataagent;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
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
		POSTGRESQL, MYSQL, H2
	}

	enum Role {
		DIMENSION, MEASURE, TIME, ID
	}

	record Field(String key, String name, Role role, String type) {
	}

	record Binding(long tenant, String key, Engine engine, String schema, List<String> views) {
	}

	record ConnectionSpec(long tenant,String key,Engine engine,String schema,List<String> views,String url,String username,String password){
        Binding binding(){return new Binding(tenant,key,engine,schema,views);}
        @Override public String toString(){return key;}
    }

	record Table(NamedParameterJdbcTemplate jdbc,String name,Engine engine) {
        String quote(String key){
            if(!identifier(key)) throw SalesPlan.invalid();
            if(engine==Engine.H2) return key;
            return engine==Engine.MYSQL ? "`"+key+"`":"\""+key+"\"";
        }
        List<Field> fields(){
            return jdbc.query("SELECT * FROM "+name+" WHERE 1=0",Map.of(),rs->{
                var fields=new ArrayList<Field>();
                var md=rs.getMetaData();
                for(int i=1;i<=md.getColumnCount();i++){
                    String key=md.getColumnLabel(i);
                    if(!identifier(key)) continue;
                    if(engine==Engine.H2) key=key.toLowerCase(java.util.Locale.ROOT);
                    Role role=switch(md.getColumnType(i)){
                        case Types.DATE,Types.TIMESTAMP,Types.TIMESTAMP_WITH_TIMEZONE -> Role.TIME;
                        case Types.SMALLINT,Types.INTEGER,Types.BIGINT,Types.DECIMAL,Types.FLOAT,Types.NUMERIC,Types.DOUBLE,Types.REAL -> Role.MEASURE;
                        case Types.CHAR,Types.VARCHAR,Types.NVARCHAR,Types.LONGVARCHAR -> Role.DIMENSION;
                        default -> null;
                    };
                    if(role==null) continue;
                    if(key.endsWith("_id")) role=Role.ID;
                    fields.add(new Field(key,LABELS.getOrDefault(key,key),role,md.getColumnTypeName(i)));
                }
                if(!fields.stream().map(Field::key).toList().containsAll(List.of("tenant_id","region","channel"))) throw SalesPlan.invalid();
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

	Warehouse(NamedParameterJdbcTemplate ledger, ObjectMapper mapper, Settings config, Environment env) {
		this.ledger = ledger;
		this.mapper = mapper;
		this.config = config;
		String path = env.getProperty("dataagent.connections");
		registry = path == null ? null : Path.of(path);
		if (config.demo() && registry != null) throw new IllegalArgumentException("演示环境不接入外部连接");
	}

	private static boolean identifier(String value) {
		return value != null && value.matches("[a-zA-Z_][a-zA-Z0-9_]{0,62}");
	}

	private List<ConnectionSpec> connections(long tenant) {
		if (registry == null) return List.of();
		try {
			var list = java.util.Arrays.stream(mapper.readValue(registry.toFile(), ConnectionSpec[].class)).filter(c -> c.tenant() == tenant).toList();
			if (list.stream().map(ConnectionSpec::key).distinct().count() != list.size()) throw new IllegalArgumentException();
			for (var c : list) {
				if (!identifier(c.key()) || "ledger".equals(c.key()) || c.engine() == Engine.H2 || !identifier(c.schema())
					|| !c.url().startsWith(c.engine() == Engine.MYSQL ? "jdbc:mysql://" : "jdbc:postgresql://") || c.views().isEmpty()
					|| !c.views().stream().allMatch(Warehouse::identifier)) throw new IllegalArgumentException();
			}
			return list;
		} catch (RuntimeException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
	}

	List<Binding> bindings(long tenant) {
		var list = new ArrayList<Binding>();
		list.add(new Binding(tenant, "ledger", config.demo() ? Engine.H2 : Engine.POSTGRESQL, "", List.of("sales_event_v")));
		for (var spec : connections(tenant))
			list.add(spec.binding());
		return list;
	}

	// 连接地址、凭据和可查询视图只从受控配置读取，不能由请求构造。
	<T> T use(long tenant, String binding, String view, Function<Table, T> action) {
		if ("ledger".equals(binding)) {
			if (!"sales_event_v".equals(view)) throw SalesScope.denied();
			return action.apply(new Table(ledger, view, config.demo() ? Engine.H2 : Engine.POSTGRESQL));
		}
		var c = connections(tenant).stream().filter(entry -> entry.key().equals(binding) && entry.views().contains(view)).findFirst()
			.orElseThrow(SalesScope::denied);
		Properties props = new Properties();
		props.setProperty("user", c.username());
		props.setProperty("password", c.password());
		boolean mysql = c.engine() == Engine.MYSQL;
		props.setProperty("connectTimeout", mysql ? "4000" : "4");
		props.setProperty("socketTimeout", mysql ? "18000" : "18");
		if (!mysql) props.setProperty("readOnlyMode", "always");
		try (var conn = DriverManager.getConnection(c.url(), props)) {
			conn.setReadOnly(true);
			var jdbc = new JdbcTemplate(new SingleConnectionDataSource(conn, true));
			jdbc.setQueryTimeout(15);
			String q = mysql ? "`" : "\"";
			return action.apply(new Table(new NamedParameterJdbcTemplate(jdbc), q + c.schema() + q + "." + q + view + q, c.engine()));
		} catch (java.sql.SQLException | DataAccessException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
	}
}
