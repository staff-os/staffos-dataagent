package io.staffos.dataagent;

import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;
import io.staffos.dataagent.Warehouse.Table;

@Service
class Datasets {
	record Source(String name, String binding) {
	}

	record Definition(String name, String source, String view, List<Field> fields) {
	}

	record Dataset(Definition draft, Definition published, int version) {
	}

	record Command(String action, String id, int revision, Source source, Definition dataset, String view) {
	}

	record Preview(List<Field> fields, List<Map<String, Object>> rows) {
	}

	private final Metadata meta;
	private final Warehouse warehouse;
	private final java.time.Clock clock;
	private final DataSettings.Settings config;

	java.time.LocalDate today() {
		return config.demo() ? weekEnd() : java.time.LocalDate.now(clock);
	}

	java.time.LocalDate weekEnd() {
		return config.demo() ? java.time.LocalDate.of(2026, 12, 14)
			: java.time.LocalDate.now(clock).with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
	}

	Datasets(Metadata meta, Warehouse warehouse, java.time.Clock clock, DataSettings.Settings config) {
		this.clock = clock;
		this.config = config;
		this.meta = meta;
		this.warehouse = warehouse;
	}

	static boolean label(String value) {
		return value != null && !value.isBlank() && value.length() <= 64 && value.equals(value.strip()) && !value.matches(".*[\\p{Cntrl}].*");
	}

	List<Asset<Source>> sources(long tenant) {
		var list = new ArrayList<Asset<Source>>();
		list.add(new Asset<>("ledger", 1, 0, new Source("销售分析库", "ledger")));
		list.addAll(meta.list(tenant, "source", Source.class));
		return list;
	}

	Source source(long tenant, String id) {
		return sources(tenant).stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow(SalesScope::denied).body();
	}

	private List<Field> fields(long tenant, String binding, String view) {
		return warehouse.use(tenant, binding, view, Table::fields);
	}

	Definition sales(long tenant) {
		return new Definition("销售入账流水", "ledger", "sales_event_v", fields(tenant, "ledger", "sales_event_v"));
	}

	List<Asset<Dataset>> visible(Actor actor) {
		var list = new ArrayList<Asset<Dataset>>();
		boolean admin = actor.steward() && actor.has("data:manage");
		var sales = sales(actor.tenant());
		if (admin || allColumns(actor) && actor.datasets().contains("sales@1")) list.add(new Asset<>("sales", 1, 0, new Dataset(sales, sales, 1)));
		for (var asset : meta.list(actor.tenant(), "dataset", Dataset.class)) {
			var d = asset.body();
			if (admin)
				list.add(asset);
			else if (d.published() != null && allColumns(actor) && actor.datasets().contains(asset.id() + "@" + d.version())) {
				list.add(new Asset<>(asset.id(), asset.revision(), 0, new Dataset(null, d.published(), d.version())));
			}
		}
		return list;
	}

	static boolean allColumns(Actor actor) {
		var scope = actor.scope();
		return scope.metrics().containsAll(List.of(SalesPlan.Metric.values())) && scope.dimensions().containsAll(List.of(SalesPlan.Dimension.values()));
	}

	Definition published(Actor actor, String id, int version) {
		if (!allColumns(actor)) throw SalesScope.denied();
		var dataset = visible(actor).stream().filter(a -> a.id().equals(id)).findFirst().orElseThrow(SalesScope::denied).body();
		if (dataset.published() == null) throw SalesScope.denied();
		if (dataset.version() != version) throw Metadata.conflict();
		return dataset.published();
	}

	<T> T use(long tenant, Definition definition, Function<Table, T> action) {
		Source source = source(tenant, definition.source());
		return warehouse.use(tenant, source.binding(), definition.view(), action);
	}

	// 销售周报与数据中心共享受控的数据源和视图映射。
	<T> T weekly(long tenant, Function<Table, T> action) {
		return use(tenant, sales(tenant), action);
	}

	private Definition validate(long tenant, Definition d) {
		if (d == null || !label(d.name()) || d.fields() == null || d.fields().isEmpty() || d.fields().size() > 64) throw SalesPlan.invalid();
		var available = fields(tenant, source(tenant, d.source()).binding(), d.view()).stream().collect(Collectors.toMap(Field::key, f -> f));
		if (d.fields().stream().anyMatch(java.util.Objects::isNull)) throw SalesPlan.invalid();
		if (d.fields().stream().map(Field::key).distinct().count() != d.fields().size()
			|| d.fields().stream().map(Field::name).distinct().count() != d.fields().size()) throw SalesPlan.invalid();
		for (var f : d.fields()) {
			Field ref = available.get(f.key());
			if (ref == null || !label(f.name()) || f.role() == null || !ref.type().equals(f.type())
				|| (f.role() == Role.MEASURE || f.role() == Role.TIME) && ref.role() != f.role()) throw SalesPlan.invalid();
		}
		return d;
	}

	Object manage(Actor actor,Command c){
        actor.manage("data:manage");
        meta.lockCatalog(actor.tenant());
        long tenant=actor.tenant();
        if(c.action()==null || c.revision()<0) throw SalesPlan.invalid();
        return switch(c.action()){
            case "inspect" -> fields(tenant,source(tenant,c.id()).binding(),c.view());
            case "test","source" -> {
                var item=c.source();
                if(item==null || !label(item.name())) throw SalesPlan.invalid();
                var binding=warehouse.bindings(tenant).stream().filter(b->b.key().equals(item.binding())).findFirst().orElseThrow(SalesScope::denied);
                for(String view:binding.views()) fields(tenant,item.binding(),view);
                if("test".equals(c.action())) yield binding;
                if(c.id()!=null && !meta.require(tenant,"source",c.id(),Source.class).body().binding().equals(item.binding())) ensureUnused(tenant,c.id());
                yield meta.save(actor,"source",c.id(),c.revision(),item);
            }
            case "deleteSource" -> {
                meta.require(tenant,"source",c.id(),Source.class);
                ensureUnused(tenant,c.id());
                meta.save(actor,"source",c.id(),c.revision(),null);
                yield Map.of("deleted",true);
            }
            case "save","publish" -> {
                var body=validate(tenant,c.dataset());
                var old=c.id()==null?new Dataset(null,null,0):meta.require(tenant,"dataset",c.id(),Dataset.class).body();
                boolean publish="publish".equals(c.action());
                yield meta.save(actor,"dataset",c.id(),c.revision(),
                    new Dataset(body,publish?body:old.published(),old.version()+(publish?1:0)));
            }
            case "deleteDraft" -> {
                var item=meta.require(tenant,"dataset",c.id(),Dataset.class);
                if(item.body().published()!=null) throw Metadata.conflict();
                meta.save(actor,"dataset",c.id(),c.revision(),null);
                yield Map.of("deleted",true);
            }
            default -> throw SalesPlan.invalid();
        };
    }

	private void ensureUnused(long tenant, String id) {
		if (meta.list(tenant, "dataset", Dataset.class).stream().map(Asset::body)
			.anyMatch(d -> id.equals(d.draft().source()) || d.published() != null && id.equals(d.published().source()))) throw Metadata.conflict();
	}

	private <T> T inspect(Actor actor, String id, int version, Function<ScopedView, T> read) {
		actor.require("data:preview");
		var d = published(actor, id, version);
		var scope = actor.scope();
		return use(actor.tenant(), d, table -> {
			var selected = d.fields().stream().map(f -> table.quote(f.key())).collect(Collectors.joining(","));
			String where = " WHERE tenant_id=:tenant AND region IN (:regions) AND channel IN (:channels)";
			var params = new java.util.HashMap<String, Object>(Map.of("tenant", actor.tenant(), "regions", scope.regions(), "channels", scope.channels()));
			if ("ledger".equals(source(actor.tenant(), d.source()).binding())) {
				where += " AND batch_id=(SELECT batch_id FROM sales_batch_v WHERE tenant_id=:tenant AND complete=TRUE AND start_day=:start AND end_exclusive=:end)";
				var end = weekEnd();
				params.put("start", end.minusWeeks(2));
				params.put("end", end);
			}
			String statement = "SELECT " + selected + " FROM " + table.name() + where;
			return read.apply(new ScopedView(table, d.fields(), statement, params));
		});
	}

	ScopedView.Profile profile(Actor actor, String id, int version) {
		actor.require("data:profile");
		return inspect(actor, id, version, view -> view.profile(version));
	}

	Preview preview(Actor actor, String id, int version) {
		return inspect(actor, id, version, view -> {
			var rows = view.table().jdbc().query(view.statement() + " LIMIT 20", view.parameters(), (rs, index) -> {
				Map<String, Object> row = new LinkedHashMap<>();
				int pos = 1;
				for (Field f : view.fields()) {
					String value = rs.getString(pos++);
					row.put(f.key(), value != null && value.length() > 200 ? value.substring(0, 200) : value);
				}
				return row;
			});
			return new Preview(view.fields(), rows);
		});
	}
}
