package io.staffos.dataagent;

import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Datasets.Definition;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Engine;
import io.staffos.dataagent.Warehouse.Table;

/** 每个任务使用独立临时库。顺序打开输入，避免多来源同时长期占用连接池。 */
final class PreparationEngine {
	private static final Semaphore SLOTS = new Semaphore(2);
	record Counts(long input, long appended, long changed, long filtered, long duplicates, long output, List<Long> affected,
			long excluded, List<Long> groupHits, List<Long> zeroDivisors) {}
	record Completed(Table table, Counts counts) {}
	record Preview(Datasets.Preview preview, Counts counts) {}
	private final JdbcTemplate jdbc;
	private final Definition raw;
	private final Definition model;
	private final Actor actor;
	private final List<String> keys;
	private final List<Integer> positions;
	private final Table table;
	private final RowFilters filters;
	private final Calculations calculations;
	private long remaining = 512L * 1024 * 1024;
	private long input, appended, changed, filtered;
	private final long[] affected;

	static <T> T run(Datasets datasets, Actor actor, Definition projection, Function<Completed,T> consume) {
		var spec = projection.preparation();
		// 受限用户在完整发布规则执行后投影，避免隐藏的去重键改变统计口径。
		var model = spec.original() == null ? projection : spec.original();
		var before = datasets.revisions(actor.tenant(),model);
		if (before == null) throw SalesScope.denied();
		return Federation.temporary(SLOTS, jdbc -> {
			var task = new PreparationEngine(jdbc, model, actor);
			datasets.use(actor,task.raw,main -> { task.load(main,null); return null; });
			for (var a : spec.append()) datasets.appendSource(actor,a,src -> {
				Preparation.checkMapping(task.raw,a,src.fields());
				task.load(src,a);
				return null;
			});
			var result = consume.apply(task.finish(projection));
			if (!before.equals(datasets.revisions(actor.tenant(),model))) throw Metadata.conflict();
			return result;
		});
	}

	private PreparationEngine(JdbcTemplate jdbc, Definition model, Actor actor) {
		this.jdbc = jdbc;
		this.actor = actor;
		this.model = model;
		this.raw = Preparation.raw(model);
		var all = new LinkedHashSet<>(List.of("tenant_id","region","channel"));
		model.fields().forEach(f -> all.add(f.key()));
		this.keys = List.copyOf(all);
		this.calculations = Calculations.compile(model, keys);
		this.filters = RowFilters.compile(model.preparation().filter(), model.fields(), keys);
		this.affected = new long[model.preparation().steps().size()];
		this.positions = model.preparation().steps().stream().map(s -> keys.indexOf(s.key())).toList();
		this.table = new Table(new NamedParameterJdbcTemplate(jdbc), "prepared_rows", Engine.POSTGRESQL);
	}

	private void create(ResultSetMetaData md) throws SQLException {
		var columns = new ArrayList<String>();
		for (int i=0; i<keys.size(); i++) {
			var key = keys.get(i);
			if (i >= calculations.physicalCount()) {
				var field = model.preparation().calculations().get(i - calculations.physicalCount()).output();
				columns.add(table.quote(key) + (field.role() == Warehouse.Role.MEASURE ? " DECFLOAT(100000)" : " VARCHAR(4096)"));
				continue;
			}
			String type = Federation.type(md, i+1);
			for (var step : model.preparation().steps()) {
				if (key.equals(step.key()) && step.converts()) type = step.op() == Preparation.Op.TO_DATE ? "DATE" : "DECFLOAT(100000)";
			}
			if (type.startsWith("NUMERIC")) type = "DECFLOAT(100000)";
			columns.add(table.quote(key) + " " + type);
		}
		jdbc.execute("CREATE TABLE prepared_rows (" + String.join(",",columns) + ")");
	}

	private void load(Table source, Preparation.Append extra) {
		String cols = keys.subList(0, calculations.physicalCount()).stream().map(k -> extra == null ? k : extra.mapping().getOrDefault(k,k))
			.map(source::quote).collect(Collectors.joining(","));
		String query = "SELECT " + cols + " FROM " + source.name() + " WHERE " + ScopedView.scope("") + " LIMIT " + (1_000_001L-input);
		var insert = "INSERT INTO prepared_rows VALUES (" + String.join(",", java.util.Collections.nCopies(keys.size(),"?")) + ")";
		QueryControl.execute(source.jdbc(), query, ScopedView.parameters(actor), statement -> {
			if (source.engine() == Engine.POSTGRESQL || source.engine() == Engine.MYSQL) {
				statement.getConnection().setAutoCommit(false);
				statement.setFetchSize(source.engine()==Engine.MYSQL ? Integer.MIN_VALUE : 1000);
			}
			try (var rs = statement.executeQuery()) {
				if (extra == null) create(rs.getMetaData());
				var batch = new ArrayList<Object[]>();
				while (rs.next()) {
					if (++input > 1_000_000) throw limit();
					if (input%500 == 0) QueryControl.checkpoint();
					if (extra != null) appended++;
					Object[] row = new Object[keys.size()];
					for (int i=0;i<calculations.physicalCount();i++) {
						row[i] = rs.getObject(i+1);
						charge(row[i]);
					}
					if (!clean(row)) { filtered++; continue; }
					batch.add(row);
					if (batch.size() >= 250) {
						jdbc.batchUpdate(insert,batch);
						batch.clear();
						jdbc.execute("COMMIT");
					}
				}
				if (!batch.isEmpty()) jdbc.batchUpdate(insert,batch);
				jdbc.execute("COMMIT");
				return null;
			}
		});
	}

	private boolean clean(Object[] row) {
		boolean different = false;
		var steps = model.preparation().steps();
		for (int i=0;i<steps.size();i++) {
			int index = positions.get(i);
			var previous = row[index];
			var value = Preparation.apply(steps.get(i),previous);
			if (Preparation.discarded(value)) { affected[i]++; return false; }
			if (!Objects.equals(previous,value)) {
				charge(value);
				affected[i]++;
				row[index] = value;
				different = true;
			}
		}
		calculations.apply(row, this::charge);
		if (!filters.keep(row)) return false;
		if (different) changed++;
		return true;
	}

	private void charge(Object value) {
		remaining -= value instanceof String s ? 24L + 2L*s.length() : 48L;
		if (remaining < 0) throw limit();
	}

	private static ResponseStatusException limit() {
		return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"数据准备输入超限");
	}

	private Completed finish(Definition projection) {
		var spec = model.preparation();
		String from = "prepared_rows";
		long output = input-filtered;
		if (!spec.keys().isEmpty()) {
			// 空业务键不能判断为同一条记录。优先字段相等时按全部字段固定排序，不依赖驱动返回顺序。
			var partition = new ArrayList<>(List.of("tenant_id","region","channel"));
			partition.addAll(spec.keys());
			String groups = partition.stream().map(table::quote).collect(Collectors.joining(","));
			String missing = spec.keys().stream().map(k -> table.quote(k)+" IS NULL").collect(Collectors.joining(" OR "));
			String sort = (spec.orderBy()==null?"":table.quote(spec.orderBy())+" DESC NULLS LAST,")
				+ keys.stream().map(k -> table.quote(k)+" ASC NULLS LAST").collect(Collectors.joining(","));
			String rank = "row_priority";
			while (keys.contains(rank)) rank += "_";
			jdbc.execute("CREATE TABLE picked_rows AS SELECT * FROM (SELECT *, ROW_NUMBER() OVER(PARTITION BY "
				+ groups+" ORDER BY "+sort+") AS "+rank+" FROM prepared_rows) ranked WHERE "+rank+"=1 OR "+missing);
			from = "picked_rows";
			output = jdbc.queryForObject("SELECT COUNT(*) FROM picked_rows",Long.class);
		}
		var visible = new LinkedHashSet<>(List.of("tenant_id","region","channel"));
		projection.fields().forEach(f -> visible.add(f.key()));
		String cols = visible.stream().map(table::quote).collect(Collectors.joining(","));
		var result = new Table(table.jdbc(),"(SELECT "+cols+" FROM "+from+") cleaned",table.engine());
		return new Completed(result,new Counts(input,appended,changed,filtered,input-filtered-output,output,java.util.Arrays.stream(affected).boxed().toList(), filters.rejected(), filters.hits(), calculations.zeroDivisors()));
	}
}
