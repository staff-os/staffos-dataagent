package io.staffos.dataagent;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;
import io.staffos.dataagent.Warehouse.Table;

@Service
class Datasets {
	record Source(String name, String binding, String purpose, Boolean disabled) {
		Source {
			disabled = Boolean.TRUE.equals(disabled);
		}
	}

	record Definition(String name, String source, String view, List<Field> fields, String grain,
		@JsonInclude(JsonInclude.Include.NON_NULL) ModelJoin.Relation join,
		@JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> relatedFields,
		@JsonInclude(JsonInclude.Include.NON_NULL) Preparation.Spec preparation) {
		Definition(String name, String source, String view, List<Field> fields, String grain,
				ModelJoin.Relation join, Map<String,String> relatedFields) {
			this(name,source,view,fields,grain,join,relatedFields,null);
		}

		Definition {
			relatedFields = relatedFields == null ? Map.of() : relatedFields;
		}

		Definition(String name, String source, String view, List<Field> fields, String grain) {
			this(name, source, view, fields, grain, null, Map.of());
		}

		Definition withFields(List<Field> visible) {
			var related = new LinkedHashMap<String, String>();
			for (Field field : visible) {
				if (relatedFields.containsKey(field.key())) related.put(field.key(), relatedFields.get(field.key()));
			}
			return new Definition(name, source, view, visible, grain, join == null ? null : join.project(visible), related,
				preparation == null ? null : preparation.bind(this));
		}

		Definition catalog() {
			return new Definition(name, source, view, fields, grain);
		}
	}

	record Dataset(Definition draft, Definition published, int version, Long submittedBy, Boolean retired,
			@JsonInclude(JsonInclude.Include.NON_NULL) ModelRevisions.Rollback rollback) {
		Dataset(Definition draft, Definition published, int version, Long submittedBy, Boolean retired) {
			this(draft,published,version,submittedBy,retired,null);
		}
		Dataset {
			retired = Boolean.TRUE.equals(retired);
		}
	}

	record Release(String id, int version, Definition definition, boolean legacy, boolean retired) {
		String ref() {
			return id + "@" + version;
		}
	}

	record Version(String ref, String name, List<Field> fields, boolean legacy) {
	}

	record Review(String action, String id, int revision, Integer version) {
	}

	record Impact(long metrics, long studies, long boards, long subscriptions, long policies, String signature) {
	}

	enum CheckState {
		READY, CONNECTED, BINDING_UNAVAILABLE, DATABASE_UNAVAILABLE, VIEW_UNAVAILABLE, INVALID_SCHEMA
	}

	record ViewCheck(String view, CheckState state, int fieldCount, long millis) {
	}

	record ConnectionCheck(String binding, int sourceRevision, CheckState state, Instant at, List<ViewCheck> views) {
		ConnectionCheck(String binding, int sourceRevision, CheckState state, Instant at) {
			this(binding, sourceRevision, state, at, List.of());
		}
	}

	record ConnectionDetail(List<Metadata.Change<Source>> changes, List<Metadata.Change<ConnectionCheck>> checks,
		FileSources.Snapshot file, DirectConnections.Settings direct, SourceWatch.Detail monitor, List<Metadata.Change<Credentials.Event>> credentials) {
	}

	record Command(String action, String id, int revision, Source source, Definition dataset, String view, DirectConnections.Input direct, Integer version, Integer minutes, SourceIntake.Batch batch, ModelRevisions.Request rollback) {
		Command(String action, String id, int revision, Source source, Definition dataset, String view, DirectConnections.Input direct, Integer version, Integer minutes) {
			this(action, id, revision, source, dataset, view, direct, version, minutes, null, null);
		}

		Command(String action, String id, int revision, Source source, Definition dataset, String view) {
			this(action, id, revision, source, dataset, view, null, null, null);
		}
	}

	record Preview(List<Field> fields, List<Map<String, Object>> rows) {
	}

	record JoinPreview(Preview preview, ModelJoin.Summary summary) {
	}

	private final SourceWatch watch;
	private final ServiceIdentity serviceIdentity;
	private final Metadata meta;
	private final Warehouse warehouse;
	private final Materializations marts;
	private final java.time.Clock clock;
	private final DataSettings.Settings config;
	private final FileSources files;
	private final DirectConnections direct;

	java.time.LocalDate today() {
		return config.demo() ? weekEnd() : java.time.LocalDate.now(clock);
	}

	java.time.LocalDate weekEnd() {
		return config.demo() ? java.time.LocalDate.of(2026, 12, 14)
			: java.time.LocalDate.now(clock).with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
	}

	Datasets(Metadata meta, Warehouse warehouse, java.time.Clock clock, DataSettings.Settings config, FileSources files, DirectConnections direct, Materializations marts, SourceWatch watch, ServiceIdentity serviceIdentity) {
		this.serviceIdentity = serviceIdentity;
		this.watch = watch;
		this.marts = marts;
		this.clock = clock;
		this.config = config;
		this.meta = meta;
		this.warehouse = warehouse;
		this.files = files;
		this.direct = direct;
	}

	boolean canDirect() {
		return direct.enabled();
	}

	static boolean label(String value) {
		return value != null && !value.isBlank() && value.length() <= 64 && value.equals(value.strip()) && !value.matches(".*[\\p{Cntrl}].*");
	}

	static Asset<Source> ledger() {
		return new Asset<>("ledger", 1, 0, new Source("销售分析库", "ledger", null, false));
	}

	List<Asset<Source>> sources(long tenant) {
		var list = new ArrayList<Asset<Source>>();
		list.add(ledger());
		list.addAll(meta.list(tenant, "source", Source.class));
		return list;
	}

	Source source(long tenant, String id) {
		return sources(tenant).stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow(SalesScope::denied).body();
	}

	private List<Field> fields(long tenant, String binding, String view) {
		var physical = warehouse.use(tenant, binding, view, Table::fields);
		return FileSources.isBinding(binding) ? files.fields(tenant, binding, physical) : physical;
	}

	Definition sales(long tenant) {
		return new Definition("销售入账流水", "ledger", "sales_event_v", fields(tenant, "ledger", "sales_event_v"), "一行是一笔入账事件");
	}

	boolean editor(Actor actor) {
		return actor.steward() && actor.has("data:manage");
	}

	boolean reviewer(Actor actor) {
		return actor.steward() && actor.has("data:publish");
	}

	static boolean allColumns(Actor actor) {
		var scope = actor.scope();
		return scope.metrics().containsAll(List.of(SalesPlan.Metric.values())) && scope.dimensions().containsAll(List.of(SalesPlan.Dimension.values()));
	}

	private List<Asset<Dataset>> assets(long tenant) {
		return meta.list(tenant, "dataset", Dataset.class);
	}

	private Release legacy(Asset<Dataset> asset) {
		var d = asset.body();
		return new Release(asset.id(), d.version(), d.published(), true, false);
	}

	private Map<String, Release> releases(Actor actor, List<Asset<Dataset>> assets) {
		var result = new LinkedHashMap<String, Release>();
		for (var asset : meta.list(actor.tenant(), "dataset-release", Release.class)) result.put(asset.id(), asset.body());
		for (var asset : assets) {
			if (asset.body().published() == null) continue;
			var release = legacy(asset);
			result.putIfAbsent(release.ref(), release);
		}
		if ((editor(actor) || reviewer(actor) || actor.datasets().contains("sales@1")) && allColumns(actor))
			result.put("sales@1", new Release("sales", 1, sales(actor.tenant()), true, false));
		return result;
	}

	private Definition projection(Actor actor, Release release, Map<String, Source> sources) {
		var definition = release.definition();
		var source = sources.get(definition.source());
		if (release.retired() || source == null || source.disabled()) return null;
		if (definition.preparation()!=null && definition.preparation().append().stream()
			.anyMatch(a -> !sources.containsKey(a.source()) || sources.get(a.source()).disabled())) return null;
		if (definition.join() != null && definition.join().source() != null) {
			var right = sources.get(definition.join().source());
			if (right == null || right.disabled()) return null;
			for (var a : definition.join().extra()) {
				var dependency = sources.get(a.source());
				if (dependency == null || dependency.disabled()) return null;
			}
		}
		if (release.legacy() && allColumns(actor)
			&& (editor(actor) || reviewer(actor) || actor.datasets().contains(release.ref()))) return definition;
		if (!release.legacy() && (editor(actor) || reviewer(actor))) return definition;
		var keys = actor.modelFields().get(release.ref());
		if (keys == null) return null;
		var fields = definition.fields().stream().filter(f -> keys.contains(f.key())).toList();
		return fields.isEmpty() ? null : definition.withFields(fields);
	}

	Map<String, Definition> authorized(Actor actor) {
		var sources = sources(actor.tenant()).stream().collect(Collectors.toMap(Asset::id, Asset::body));
		var result = new LinkedHashMap<String, Definition>();
		releases(actor, assets(actor.tenant())).forEach((ref, release) -> {
			var definition = projection(actor, release, sources);
			if (definition != null) result.put(ref, editor(actor) || reviewer(actor) ? definition : definition.catalog());
		});
		return result;
	}

	List<Asset<Dataset>> visible(Actor actor) {
		var assets = assets(actor.tenant());
		var available = releases(actor, assets);
		boolean manage = editor(actor) || reviewer(actor);
		var sources = sources(actor.tenant()).stream().collect(Collectors.toMap(Asset::id, Asset::body));
		var list = new ArrayList<Asset<Dataset>>();
		var sales = available.remove("sales@1");
		if (sales != null && (manage || projection(actor, sales, sources) != null))
			list.add(new Asset<>("sales", 1, 0, new Dataset(null, sales.definition(), 1, null, false)));
		if (manage) {
			list.addAll(assets);
		} else {
			var latest = new LinkedHashMap<String, Release>();
			for (var release : available.values()) {
				var definition = projection(actor, release, sources);
				if (definition == null) continue;
				var visible = new Release(release.id(), release.version(), definition.catalog(), release.legacy(), false);
				latest.merge(visible.id(), visible, (a, b) -> a.version() > b.version() ? a : b);
			}
			for (var item : latest.values())
				list.add(new Asset<>(item.id(), item.version(), 0, new Dataset(null, item.definition(), item.version(), null, false)));
		}
		return list;
	}

	List<Version> grantable(Actor actor) {
		var sources = sources(actor.tenant()).stream().collect(Collectors.toMap(Asset::id, Asset::body));
		var result = new ArrayList<Version>();
		for (var release : releases(actor, assets(actor.tenant())).values()) {
			var definition = projection(actor, release, sources);
			if (definition != null) result.add(new Version(release.ref(), definition.name(), definition.fields(), release.legacy()));
		}
		return result;
	}

	Map<String, List<Version>> retirable(Actor actor) {
		return releases(actor, assets(actor.tenant())).values().stream()
			.filter(r -> !r.retired() && !"sales".equals(r.id()))
			.collect(Collectors.groupingBy(Release::id, Collectors.mapping(
				r -> new Version(r.ref(), r.definition().name(), List.of(), r.legacy()), Collectors.toList())));
	}

	Definition published(Actor actor, String id, int version) {
		if (id == null || version < 1) throw SalesPlan.invalid();
		Release release;
		if ("sales".equals(id)) {
			if (version != 1) throw Metadata.conflict();
			if (!allColumns(actor) || !editor(actor) && !reviewer(actor) && !actor.datasets().contains("sales@1"))
				throw SalesScope.denied();
			return sales(actor.tenant());
		}
		var stored = meta.find(actor.tenant(), "dataset-release", id + "@" + version, Release.class);
		if (stored.isPresent()) {
			release = stored.get().body();
		} else {
			var item = meta.require(actor.tenant(), "dataset", id, Dataset.class);
			if (item.body().published() == null) throw SalesScope.denied();
			release = legacy(item);
			if (release.version() != version) {
				if (editor(actor) || reviewer(actor)) throw Metadata.conflict();
				throw SalesScope.denied();
			}
		}
		var available = sources(actor.tenant()).stream().collect(Collectors.toMap(Asset::id, Asset::body));
		var definition = projection(actor, release, available);
		if (definition == null) throw SalesScope.denied();
		return definition;
	}

	private String partition(Actor actor, String id, int version, Definition d) {
		var revisions = revisions(actor.tenant(),d);
		return revisions == null ? null : marts.key(actor, id, version, d, revisions);
	}

	Map<String,Integer> revisions(long tenant, Definition d) {
		var revisions = new java.util.TreeMap<String,Integer>();
		for (var entry : sources(tenant)) {
			if (!references(d, entry.id())) continue;
			if (entry.body().disabled()) throw SalesScope.denied();
			if ("ledger".equals(entry.body().binding())) return null;
			revisions.put(entry.id(), entry.revision());
		}
		return revisions;
	}

	String partition(Actor actor, Materializations.Request command) {
		actor.require("data:read");
		actor.require("data:accelerate");
		actor.require("data:preview");
		var d = published(actor, command.id(), command.version());
		var key = partition(actor, command.id(), command.version(), d);
		if (key == null) throw SalesScope.denied();
		return key;
	}

	Materializations.State accelerate(Actor actor, Materializations.Request command, String key, RefreshPolicy policy, QualityReport.Basis accepted, Runnable authorize) {
		var d = published(actor, command.id(), command.version());
		if (!key.equals(partition(actor, command.id(), command.version(), d))) throw Metadata.conflict();
		long start = System.nanoTime();
		return marts.manage(key, command.action(), () -> {
			var window = "incremental".equals(command.action()) ? marts.window(key, policy) : null;
			Function<Table,Materializations.State> build = table ->
				marts.build(key, d, actor, table, start, window, policy, accepted, "checkQuality".equals(command.action()), () -> {
					authorize.run();
					if (!key.equals(partition(actor, command))) throw Metadata.conflict();
				});
			if (window != null && d.preparation() == null && d.join() != null && d.join().source() != null) {
				return withJoin(actor.tenant(), d, join -> {
					checkShape(d, join);
					return Federation.run(join, ScopedView.parameters(actor), window, ready -> build.apply(ready.table()));
				});
			}
			return use(actor, d, build);
		});
	}

	// 个人快照优先。共享批次要求调用者的版本、列和行范围完全相符，且任务授权仍有效。
	private String shared(Actor actor, String id, int version, Definition d) {
		if (!actor.has("data:preview") || !serviceIdentity.enabled()) return null;
		var item = meta.find(actor.tenant(), ServiceSchedules.KIND, id+"@"+version, ServiceSchedules.Plan.class);
		if (item.isEmpty()) return null;
		var p = item.get().body();
		if (!p.enabled() || p.success()==null || !p.regions().equals(actor.scope().regions()) || !p.channels().equals(actor.scope().channels())
			|| !p.fields().equals(d.fields().stream().map(Field::key).toList())) return null;
		try {
			var worker = serviceIdentity.worker(actor.tenant(),p);
			var pins = revisions(actor.tenant(),d);
			if (!p.revisions().equals(pins) || !published(worker,id,version).equals(d)) return null;
			return marts.key(worker,id,version,d,pins);
		} catch (RuntimeException unavailable) {
			return null;
		}
	}

	record ServiceBatch(String batch, Instant expires) {}

	ServiceBatch serviceBatch(Actor actor, Materializations.Request c) {
		var d = published(actor,c.id(),c.version());
		var service = shared(actor,c.id(),c.version(),d);
		if (service==null) return null;
		var state = marts.manage(service,"status",null);
		if (state.batch()==null || !state.expires().isAfter(Instant.now()) || !service.equals(shared(actor,c.id(),c.version(),d))) return null;
		return new ServiceBatch(state.batch(),state.expires());
	}

	<T> T query(Actor actor, String id, int version, Definition d, boolean sumsOnly, ScanPlan plan, java.util.function.BiFunction<Table,String,T> read) {
		if ("ledger".equals(d.source()) || !actor.has("data:accelerate")) return scan(actor, d, plan, null, table -> read.apply(table, null));
		var key = partition(actor, id, version, d);
		var result = marts.read(key, sumsOnly, read, () -> {
			String service = shared(actor,id,version,d);
			var value = marts.read(service,sumsOnly,read,() -> scan(actor,d,plan,null,table -> read.apply(table,null)));
			if (service != null && !service.equals(shared(actor,id,version,d))) throw Metadata.conflict();
			return value;
		});
		if (key != null && !key.equals(partition(actor, id, version, d))) throw Metadata.conflict();
		return result;
	}

	<T> T use(long tenant, Definition definition, Function<Table, T> action) {
		Source source = source(tenant, definition.source());
		if (source.disabled()) throw SalesScope.denied();
		return warehouse.use(tenant, source.binding(), definition.view(), table -> {
			if (!"ledger".equals(source.binding())) {
				var types = table.fields().stream().collect(Collectors.toMap(Field::key, Field::type));
				if (definition.fields().stream().anyMatch(f -> !f.type().equals(types.get(f.key())))) throw Metadata.conflict();
			}
			return action.apply(table);
		});
	}

	<T> T appendSource(Actor actor, Preparation.Append append, Function<Table,T> action) {
		var source = source(actor.tenant(), append.source());
		if (source.disabled() || "ledger".equals(source.binding())) throw SalesScope.denied();
		return warehouse.use(actor.tenant(),source.binding(),append.view(),action);
	}

	<T> T scan(Actor actor, Definition d, ScanPlan plan, List<ScanPlan.Stage> stages, Function<Table,T> read) {
		if (d.preparation()!=null || d.join()==null || d.join().source()==null) return use(actor,d,read);
		return withJoin(actor.tenant(), d, join -> {
			// 先校验发布的完整结构。裁剪输出不能绕过失效字段、维表唯一性和中间关联键检查。
			checkShape(d, join);
			var projected = new ModelJoin(join.main(),join.related(),plan.project(d),join.others());
			return Federation.optimized(projected,ScopedView.parameters(actor),plan.main(d),stages,ready -> read.apply(ready.table()));
		});
	}

	ScanPlan.Report diagnose(Actor actor, String id, int version, ScanPlan.Trial trial) {
		actor.manage("data:manage");
		actor.require("data:profile");
		actor.require("data:preview");
		var d = published(actor,id,version);
		var before = revisions(actor.tenant(),d);
		if (before==null) throw SalesPlan.invalid();
		var plan = ScanPlan.validated(actor,d,trial);
		var stages = new ArrayList<ScanPlan.Stage>();
		long start = System.nanoTime();
		ScanPlan.Report report;
		if (d.preparation()!=null) {
			report = PreparationEngine.run(this,actor,d,ready -> {
				var counts = ready.counts();
				stages.add(new ScanPlan.Stage("prepare",counts.input(),d.fields().size(),0,(System.nanoTime()-start)/1000000));
				return plan.measure(actor,d,"PREPARE",stages,ready.table(),start);
			});
		} else {
			String strategy = d.join()==null ? "SOURCE" : d.join().source()==null ? "DATABASE" : "CROSS";
			report = scan(actor,d,plan,stages,table -> plan.measure(actor,d,strategy,stages,table,start));
		}
		if (!d.equals(published(actor,id,version)) || !before.equals(revisions(actor.tenant(),d))) throw Metadata.conflict();
		return report;
	}

	<T> T use(Actor actor, Definition definition, Function<Table, T> action) {
		if (definition.preparation()!=null) return PreparationEngine.run(this, actor, definition, ready -> action.apply(ready.table()));
		if (definition.join() == null) return use(actor.tenant(), definition, action);
		return withJoin(actor.tenant(), definition, join -> {
			checkShape(definition, join);
			var params = ScopedView.parameters(actor);
			return executeJoin(join, params, ready -> action.apply(ready.table()));
		});
	}

	private <T> T executeJoin(ModelJoin join, Map<String,Object> params, Function<Federation.Joined,T> action) {
		if (join.definition().join().source() != null) return Federation.run(join, params, action);
		join.requireUnique(params, true);
		return action.apply(new Federation.Joined(join.table(), () -> join.summary(params)));
	}

	private <T> T withJoin(long tenant, Definition definition, Function<ModelJoin, T> action) {
		var relation = definition.join();
		if (relation.view() == null || relation.leftKey() == null || relation.rightKey() == null
			|| relation.kind() == null || relation.source() == null && relation.view().equals(definition.view())) throw SalesPlan.invalid();
		var source = source(tenant, definition.source());
		if (source.disabled()) throw SalesScope.denied();
		if ("ledger".equals(source.binding())) throw SalesPlan.invalid();
		if (relation.source() != null) {
			var right = source(tenant, relation.source());
			if (right.disabled()) throw SalesScope.denied();
			if ("ledger".equals(right.binding()) || right.binding().equals(source.binding())) throw SalesPlan.invalid();
			var result = warehouse.use(tenant, source.binding(), definition.view(), main ->
				warehouse.use(tenant, right.binding(), relation.view(), related ->
					openArms(tenant, new ModelJoin(main, related, definition), action)));
			if (!source.equals(source(tenant, definition.source())) || !right.equals(source(tenant, relation.source())))
				throw Metadata.conflict();
			return result;
		}
		if (FileSources.isBinding(source.binding())) throw SalesPlan.invalid();
		T result = warehouse.join(tenant, source.binding(), definition.view(), relation.view(),
			(main, related) -> action.apply(new ModelJoin(main, related, definition)));
		if (!source.equals(source(tenant, definition.source()))) throw Metadata.conflict();
		return result;
	}

	private <T> T openArms(long tenant, ModelJoin join, Function<ModelJoin,T> action) {
		var arms = join.definition().join().extra();
		int index = join.others().size();
		if (index == arms.size()) return action.apply(join);
		var arm = arms.get(index);
		var dependency = source(tenant, arm.source());
		if (dependency.disabled() || "ledger".equals(dependency.binding())) throw SalesScope.denied();
		var result = warehouse.use(tenant, dependency.binding(), arm.view(), table -> {
			var tables = new ArrayList<>(join.others());
			tables.add(table);
			return openArms(tenant, new ModelJoin(join.main(), join.related(), join.definition(), tables), action);
		});
		if (!dependency.equals(source(tenant, arm.source()))) throw Metadata.conflict();
		return result;
	}

	private static void checkShape(Definition definition, ModelJoin join) {
		Map<String, Field> available;
		try {
			available = join.available();
		} catch (ResponseStatusException e) {
			if (e.getStatusCode().value() == 400) throw Metadata.conflict();
			throw e;
		}
		for (var field : definition.fields()) {
			var physical = available.get(field.key());
			if (physical == null || !field.type().equals(physical.type())) throw Metadata.conflict();
		}
	}

	// 销售周报与数据中心共享受控的数据源和视图映射。
	<T> T weekly(long tenant, Function<Table, T> action) {
		return use(tenant, sales(tenant), action);
	}

	private Definition validate(Actor actor, Definition d, boolean publishing) {
		long tenant = actor.tenant();
		checkDefinition(d);
		if (d.preparation()!=null) {
			Preparation.validate(d);
			var raw = Preparation.raw(d);
			validate(actor,raw,false);
			if ("ledger".equals(source(tenant,d.source()).binding())) throw SalesScope.denied();
			for (var a : d.preparation().append()) appendSource(actor,a,t -> {
				Preparation.checkMapping(raw,a,t.fields());
				return null;
			});
			if (publishing) {
				if (raw.join()!=null) withJoin(tenant,raw,j -> { j.requireUnique(Map.of("tenant",tenant),false); return null; });
				PreparationEngine.run(this,actor,d,PreparationEngine.Completed::counts);
			}
			return d;
		}
		var source = source(tenant, d.source());
		if (source.disabled()) throw SalesScope.denied();
		if (d.join() == null) {
			checkFields(d, fields(tenant, source.binding(), d.view()).stream().collect(Collectors.toMap(Field::key, Function.identity())));
		} else {
			withJoin(tenant, d, join -> {
				checkFields(d, join.available());
				if (publishing) {
					join.requireUnique(Map.of("tenant", tenant), false);
					if (d.join().source() != null) executeJoin(join, ScopedView.parameters(actor), ready -> ready.summary().get());
				}
				return d;
			});
		}
		return d;
	}

	static void checkDefinition(Definition d) {
		if (d == null || !label(d.source()) || !label(d.name()) || d.view() == null || d.fields() == null || d.fields().isEmpty()
			|| d.fields().size() > 64 || d.grain() != null && !label(d.grain())
			|| d.fields().stream().anyMatch(f -> f == null || f.key() == null)) throw SalesPlan.invalid();
		var keys = d.fields().stream().map(Field::key).collect(Collectors.toSet());
		if (keys.size() != d.fields().size() || !keys.containsAll(d.relatedFields().keySet())
			|| d.join() == null && !d.relatedFields().isEmpty()
			|| d.join() != null && d.join().extra().stream().anyMatch(a -> !keys.containsAll(a.outputs().keySet()))
			|| d.fields().stream().map(Field::name).distinct().count() != d.fields().size()) throw SalesPlan.invalid();
	}

	private static void checkFields(Definition d, Map<String, Field> available) {
		for (var f : d.fields()) {
			Field ref = available.get(f.key());
			if (ref == null || !label(f.name()) || f.role() == null || !ref.type().equals(f.type())
				|| (f.role() == Role.MEASURE || f.role() == Role.TIME) && ref.role() != f.role()
				|| f.description() != null && (f.description().length() > 240 || f.description().chars().anyMatch(Character::isISOControl)))
				throw SalesPlan.invalid();
		}
	}

	Object manage(Actor actor, Command command) {
		actor.manage("data:manage");
		if (command.action() == null || command.revision() < 0) throw SalesPlan.invalid();
		long tenant = actor.tenant();
		if ("watch".equals(command.action()) || "acceptSchema".equals(command.action())) return watch.configure(actor, command);
		if ("diagnose".equals(command.action())) return diagnose(actor, command);
		if ("discover".equals(command.action())) {
			actor.require("data:preview");
			var d = command.dataset();
			if (d == null || d.join() == null || d.join().source() == null || !d.join().extra().isEmpty()) throw SalesPlan.invalid();
			var left = source(tenant, d.source());
			var right = source(tenant, d.join().source());
			if (left.disabled() || right.disabled() || "ledger".equals(left.binding()) || "ledger".equals(right.binding())) throw SalesScope.denied();
			return warehouse.use(tenant, left.binding(), d.view(), a -> warehouse.use(tenant, right.binding(), d.join().view(),
				b -> Discovery.find(a, b, ScopedView.parameters(actor))));
		}
		if ("previewJoin".equals(command.action())) {
			checkDefinition(command.dataset());
			Preparation.validate(command.dataset());
			return draftPreview(actor, Preparation.raw(command.dataset()));
		}
		if ("previewPreparation".equals(command.action())) {
			actor.require("data:preview");
			actor.require("data:profile");
			var d = validate(actor,command.dataset(),false);
			if (d.preparation()==null) throw SalesPlan.invalid();
			return PreparationEngine.run(this,actor,d,ready -> new PreparationEngine.Preview(
				sample(scoped(actor,d,ready.table())), ready.counts()));
		}
		if ("testDirect".equals(command.action())) return updateDirect(actor, command, false);
		if ("inspect".equals(command.action())) {
			var source = source(tenant, command.id());
			if (source.disabled()) throw SalesScope.denied();
			return fields(tenant, source.binding(), command.view());
		}
		if ("connection".equals(command.action())) {
			var source = source(tenant, command.id());
			return new ConnectionDetail(meta.changes(tenant, "source", command.id(), Source.class),
				meta.changes(tenant, "source-check", command.id(), ConnectionCheck.class),
				FileSources.isBinding(source.binding()) ? files.snapshot(tenant, source.binding()) : null,
				DirectConnections.isBinding(source.binding()) ? direct.settings(tenant, source.binding()) : null, watch.detail(tenant, command.id()),
				meta.changes(tenant, Credentials.KIND, command.id(), Credentials.Event.class));
		}
		meta.lockCatalog(tenant);
		return switch (command.action()) {
			case "test", "source" -> updateSource(actor, command);
			case "saveDirect" -> updateDirect(actor, command, true);
			case "disableSource", "enableSource" -> {
				var stored = meta.require(tenant, "source", command.id(), Source.class);
				var item = stored.body();
				boolean disabled = "disableSource".equals(command.action());
				if (item.disabled() == disabled) throw Metadata.conflict();
				var check = disabled ? null : check(tenant, item.binding(), stored.revision() + 1);
				if (check != null && check.state() != CheckState.READY)
					throw new ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
				var saved = meta.save(actor, "source", stored.id(), command.revision(), new Source(item.name(), item.binding(), item.purpose(), disabled));
				if (check != null) recordCheck(actor, saved.id(), check);
				yield saved;
			}
			case "deleteSource" -> {
				var stored = meta.require(tenant, "source", command.id(), Source.class);
				ensureUnused(tenant, command.id());
				meta.find(tenant, SourceWatch.KIND, stored.id(), SourceWatch.Watch.class)
					.ifPresent(w -> meta.save(actor, SourceWatch.KIND, w.id(), w.revision(), null));
				meta.save(actor, "source", command.id(), command.revision(), null);
				if (FileSources.isBinding(stored.body().binding())) files.delete(actor, stored.body().binding());
				if (DirectConnections.isBinding(stored.body().binding())) {
					direct.delete(tenant, stored.body().binding());
					meta.find(tenant, Credentials.KIND, stored.id(), Credentials.Event.class)
						.ifPresent(c -> meta.save(actor, Credentials.KIND, c.id(), c.revision(), null));
				}
				yield Map.of("deleted", true);
			}
			case "requestRollback" -> requestRollback(actor,command);
			case "restoreVersion" -> {
				if (command.version() == null || command.dataset() != null || command.source() != null || command.direct() != null
					|| command.view() != null || "sales".equals(command.id())) throw SalesPlan.invalid();
				var asset = meta.require(tenant, "dataset", command.id(), Dataset.class);
				var old = asset.body();
				if (asset.revision() != command.revision() || old.submittedBy() != null || command.version() >= old.version()
					|| old.draft() != null && !old.draft().equals(old.published())) throw Metadata.conflict();
				// 仅从仍可用的历史发布版本派生草稿。现行版本、旧授权和引用均保持不变。
				var restored = validate(actor, published(actor, asset.id(), command.version()), true);
				yield meta.save(actor, "dataset", asset.id(), asset.revision(),
					new Dataset(restored, old.published(), old.version(), null, old.retired()));
			}
			case "save", "submit" -> {
				boolean submit = "submit".equals(command.action());
				var body = validate(actor, command.dataset(), submit);
				var old = command.id() == null ? new Dataset(null, null, 0, null, false)
					: meta.require(tenant, "dataset", command.id(), Dataset.class).body();
				if (old.rollback()!=null) throw Metadata.conflict();
				if (submit && !label(body.grain())) throw SalesPlan.invalid();
				yield meta.save(actor, "dataset", command.id(), command.revision(),
					new Dataset(body, old.published(), old.version(), submit ? actor.uid() : null, old.retired()));
			}
			case "deleteDraft" -> {
				var item = meta.require(tenant, "dataset", command.id(), Dataset.class);
				if (item.body().published() != null) throw Metadata.conflict();
				meta.save(actor, "dataset", command.id(), command.revision(), null);
				yield Map.of("deleted", true);
			}
			default -> throw SalesPlan.invalid();
		};
	}

	private Object updateSource(Actor actor, Command command) {
		var input = command.source();
		if (input == null || !label(input.name()) || input.binding() == null
			|| input.purpose() != null && !label(input.purpose())) throw SalesPlan.invalid();
		long tenant = actor.tenant();
		var stored = command.id() == null || "ledger".equals(command.id()) ? null : meta.require(tenant, "source", command.id(), Source.class);
		if (DirectConnections.isBinding(input.binding()) || stored != null && DirectConnections.isBinding(stored.body().binding())) {
			if (!"test".equals(command.action()) || stored == null || !stored.body().binding().equals(input.binding()))
				throw SalesScope.denied();
		}
		if ((FileSources.isBinding(input.binding()) || stored != null && FileSources.isBinding(stored.body().binding()))
			&& (stored == null || !stored.body().binding().equals(input.binding()))) throw SalesScope.denied();
		var result = check(tenant, input.binding(), stored == null ? 0 : stored.revision());
		if ("test".equals(command.action())) {
			if (stored != null && stored.body().binding().equals(input.binding())) recordCheck(actor, stored.id(), result);
			if ("ledger".equals(command.id()) && "ledger".equals(input.binding())) recordCheck(actor, "ledger", new ConnectionCheck("ledger", 1, result.state(), result.at()));
			return result;
		}
		if ("ledger".equals(command.id())) throw SalesScope.denied();
		if (stored != null && !stored.body().binding().equals(input.binding())) ensureUnused(tenant, stored.id());
		if (result.state() == CheckState.INVALID_SCHEMA) throw SalesPlan.invalid();
		if (result.state() == CheckState.BINDING_UNAVAILABLE) throw SalesScope.denied();
		if (result.state() != CheckState.READY) throw new ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
		var source = new Source(input.name(), input.binding(), input.purpose(), stored != null && stored.body().disabled());
		var saved = meta.save(actor, "source", command.id(), command.revision(), source);
		recordCheck(actor, saved.id(), new ConnectionCheck(source.binding(), saved.revision(), result.state(), result.at()));
		return saved;
	}

	private Object updateDirect(Actor actor, Command command, boolean save) {
		long tenant = actor.tenant();
		var stored = command.id() == null ? null : meta.require(tenant, "source", command.id(), Source.class);
		String binding = stored == null ? null : stored.body().binding();
		if (stored != null && !DirectConnections.isBinding(binding)) throw SalesScope.denied();
		var prepared = direct.prepare(tenant, binding, command.direct(), save);
		if (save) {
			var input = command.source();
			if (input == null || !label(input.name()) || input.binding() != null
				|| input.purpose() != null && !label(input.purpose())) throw SalesPlan.invalid();
			if (stored != null && !prepared.settings().sameData(direct.settings(tenant, binding))) ensureUnused(tenant, stored.id());
		}
		CheckState state;
		try {
			warehouse.probe(prepared.spec());
			state = prepared.spec().views().isEmpty() ? CheckState.CONNECTED : CheckState.READY;
		} catch (Warehouse.ConnectionUnavailable e) {
			state = CheckState.DATABASE_UNAVAILABLE;
		} catch (ResponseStatusException e) {
			state = e.getStatusCode().value() == 400 ? CheckState.INVALID_SCHEMA : CheckState.VIEW_UNAVAILABLE;
		}
		if (!save) return new ConnectionCheck(binding, command.revision(), state, Instant.now(clock));
		if (state == CheckState.INVALID_SCHEMA) throw SalesPlan.invalid();
		if (state != CheckState.READY) throw new ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
		direct.save(actor, prepared, stored != null);
		var input = command.source();
		var source = new Source(input.name(), prepared.spec().key(), input.purpose(), stored != null && stored.body().disabled());
		var saved = meta.save(actor, "source", command.id(), command.revision(), source);
		recordCheck(actor, saved.id(), new ConnectionCheck(source.binding(), saved.revision(), state, Instant.now(clock)));
		if (command.direct().password() != null && !command.direct().password().isEmpty())
			Credentials.log(meta, actor, saved, stored == null ? "REGISTER" : "UPDATE");
		return saved;
	}

	Asset<Source> registerFile(Actor actor, FileSources.Staged staged, String name) {
		meta.lockCatalog(actor.tenant());
		files.register(actor, staged);
		var source = meta.save(actor, "source", null, 0, new Source(name, staged.key(), null, false));
		recordCheck(actor, source.id(), new ConnectionCheck(staged.key(), source.revision(), CheckState.READY, Instant.now(clock)));
		return source;
	}

	// 仅诊断服务端已登记的连接，慢探测不占用目录写锁。保存前重新核对修订。
	private ConnectionCheck diagnose(Actor actor, Command command) {
		if (command.source() != null || command.direct() != null || command.view() != null || command.dataset() != null)
			throw SalesPlan.invalid();
		return watch.inspect(actor.tenant(), actor.uid(), command.id(), command.revision(), null);
	}

	private ConnectionCheck check(long tenant, String key, int revision) {
		var state = CheckState.READY;
		try {
			var binding = warehouse.bindings(tenant).stream().filter(item -> item.key().equals(key)).findFirst().orElse(null);
			if (binding == null) {
				state = CheckState.BINDING_UNAVAILABLE;
			} else {
				for (String view : binding.views()) fields(tenant, key, view);
			}
		} catch (Warehouse.ConnectionUnavailable e) {
			state = CheckState.DATABASE_UNAVAILABLE;
		} catch (ResponseStatusException e) {
			state = e.getStatusCode().value() == 400 ? CheckState.INVALID_SCHEMA : CheckState.VIEW_UNAVAILABLE;
		}
		return new ConnectionCheck(key, revision, state, Instant.now(clock));
	}

	private void recordCheck(Actor actor, String id, ConnectionCheck check) {
		var previous = meta.find(actor.tenant(), "source-check", id, ConnectionCheck.class);
		meta.save(actor, "source-check", id, previous.map(Asset::revision).orElse(0), check);
	}

	Map<String, ConnectionCheck> checks(Actor actor) {
		return meta.list(actor.tenant(), "source-check", ConnectionCheck.class).stream().collect(Collectors.toMap(Asset::id, Asset::body));
	}

	ScopedView.Profile preflight(Actor actor, Review command) {
		actor.manage("data:publish");
		actor.require("data:preview");
		actor.require("data:profile");
		var item = meta.require(actor.tenant(), "dataset", command.id(), Dataset.class);
		if (command.version() != null || item.revision() != command.revision()
			|| item.body().submittedBy() == null || item.body().draft() == null) throw Metadata.conflict();
		var draft = validate(actor, item.body().draft(), false);
		var profile = use(actor, draft, table -> scoped(actor, draft, table).profile(item.body().version() + 1));
		if (meta.require(actor.tenant(), "dataset", item.id(), Dataset.class).revision() != item.revision()) throw Metadata.conflict();
		return profile;
	}

	Impact impact(Actor actor, Review command) {
		actor.manage("data:publish");
		var item = meta.require(actor.tenant(), "dataset", command.id(), Dataset.class);
		if (item.revision() != command.revision()) throw Metadata.conflict();
		int version = command.version() == null ? item.body().version() : command.version();
		if (version < 1 || version > item.body().version()) throw SalesPlan.invalid();
		if (version != item.body().version() && meta.find(actor.tenant(), "dataset-release", item.id() + "@" + version, Release.class).isEmpty())
			throw Metadata.conflict();
		return dependencies(actor.tenant(),item.id(),version);
	}

	Impact dependencies(long tenant,String id,int version) {
		var ref = id + "@" + version;
		var stamps = new java.util.TreeSet<String>();
		var metrics = new java.util.HashSet<String>();
		for (var a:meta.list(tenant,"release",Semantics.Release.class)) {
			var spec=a.body().spec();
			if (id.equals(spec.dataset()) && spec.version()==version) {
				metrics.add(a.body().key());
				stamps.add("metric:"+a.id()+":"+a.revision());
			}
		}
		long studies = watchAssets(tenant,stamps,"study",Studies.Notebook.class,
			s -> s.steps().stream().anyMatch(step -> metrics.contains(step.query().metric())));
		long boards = watchAssets(tenant,stamps,"board",Boards.Board.class,
			b -> b.tiles().stream().anyMatch(tile -> metrics.contains(tile.metric())));
		long subscriptions = watchAssets(tenant,stamps,"subscription",Reports.Subscription.class,
			s -> metrics.contains(s.template().metric()));
		long policies = watchAssets(tenant,stamps,"policy",StaffAccess.Policy.class,
			p -> p.enabled() && (p.datasets().contains(ref) || p.modelFields().containsKey(ref)));
		meta.find(tenant,ServiceSchedules.KIND,ref,ServiceSchedules.Plan.class)
			.ifPresent(a -> stamps.add("schedule:"+a.body().grant()+":"+a.body().reviewer()));
		// 依赖数量相同也可能是另一份授权，复核时一并比对版本指纹。
		try {
			var bytes = String.join("\n",stamps).getBytes(java.nio.charset.StandardCharsets.UTF_8);
			var signature = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
			return new Impact(metrics.size(),studies,boards,subscriptions,policies,signature);
		} catch (java.security.NoSuchAlgorithmException impossible) {
			throw new IllegalStateException(impossible);
		}
	}

	private <T> long watchAssets(long tenant, Set<String> stamps, String kind, Class<T> type, java.util.function.Predicate<T> match) {
		long count=0;
		for (var a:meta.list(tenant,kind,type)) {
			if (match.test(a.body())) {
				count++;
				stamps.add(kind+":"+a.id()+":"+a.revision());
			}
		}
		return count;
	}

	private Asset<Dataset> requestRollback(Actor actor, Command c) {
		if (config.demo()) throw SalesScope.denied();
		if (c.rollback()==null || !label(c.rollback().reason()) || c.id()==null || c.version()==null || c.version()<1
			|| c.source()!=null || c.direct()!=null || c.dataset()!=null || c.view()!=null || c.batch()!=null) throw SalesPlan.invalid();
		var asset=meta.require(actor.tenant(),"dataset",c.id(),Dataset.class);
		var old=asset.body();
		if (asset.revision()!=c.revision() || old.version()<=c.version() || old.submittedBy()!=null || old.retired()
			|| old.draft()!=null && !old.draft().equals(old.published())) throw Metadata.conflict();
		var target=validate(actor,published(actor,asset.id(),c.version()),true);
		var request=new ModelRevisions.Rollback(old.version(),c.version(),c.rollback().reason(),c.rollback().isolate(),
			actor.uid(),clock.instant(),revisions(actor.tenant(),target),dependencies(actor.tenant(),asset.id(),old.version()),
			ModelRevisions.scheduled(meta,actor.tenant(),asset.id()+"@"+old.version()));
		return meta.save(actor,"dataset",asset.id(),asset.revision(),new Dataset(target,old.published(),old.version(),actor.uid(),false,request));
	}

	private void verifyRollback(Actor actor, Asset<Dataset> asset) {
		var item=asset.body();
		var plan=item.rollback();
		if (plan==null) return;
		var target=published(actor,asset.id(),plan.target());
		if (plan.from()!=item.version() || !item.draft().equals(target) || item.retired()
			|| !java.util.Objects.equals(plan.pins(),revisions(actor.tenant(),target))
			|| !plan.impact().equals(dependencies(actor.tenant(),asset.id(),item.version()))
			|| plan.scheduled()!=ModelRevisions.scheduled(meta,actor.tenant(),asset.id()+"@"+item.version())) throw Metadata.conflict();
	}

	Asset<Dataset> review(Actor actor, Review command) {
		actor.manage("data:publish");
		if (command.action() == null || command.id() == null || command.revision() < 1) throw SalesPlan.invalid();
		long tenant = actor.tenant();
		meta.lockCatalog(tenant);
		var item = meta.require(tenant, "dataset", command.id(), Dataset.class);
		var current = item.body();
		if (item.revision() != command.revision()) throw Metadata.conflict();
		if ("retire".equals(command.action())) {
			if (current.rollback()!=null) throw Metadata.conflict();
			if (command.version() == null || command.version() < 1) throw SalesPlan.invalid();
			var release = meta.find(tenant, "dataset-release", item.id() + "@" + command.version(), Release.class);
			var previous = release.map(Asset::body).orElseGet(() -> legacy(item));
			if (previous.version() != command.version() || previous.definition() == null || previous.retired()) throw Metadata.conflict();
			meta.save(actor, "dataset-release", previous.ref(), release.map(Asset::revision).orElse(0),
				new Release(previous.id(), previous.version(), previous.definition(), previous.legacy(), true));
			return meta.save(actor, "dataset", item.id(), item.revision(),
				new Dataset(current.draft(), current.published(), current.version(), current.submittedBy(), current.retired() || previous.version() == current.version()));
		}
		if (current.submittedBy() == null) throw Metadata.conflict();
		if ((!config.demo() || current.rollback()!=null) && current.submittedBy() == actor.uid()) throw SalesScope.denied();
		if ("reject".equals(command.action())) {
			return meta.save(actor, "dataset", item.id(), item.revision(),
				new Dataset(current.rollback()==null ? current.draft() : current.published(), current.published(), current.version(), null, current.retired()));
		}
		if (!"approve".equals(command.action())) throw SalesPlan.invalid();
		verifyRollback(actor,item);
		var approved = validate(actor, current.draft(), true);
		if (current.published() != null) {
			var previous = legacy(item);
			if (meta.find(tenant, "dataset-release", previous.ref(), Release.class).isEmpty())
				meta.save(actor, "dataset-release", previous.ref(), 0, previous);
		}
		var release = new Release(item.id(), current.version() + 1, approved, false, false);
		meta.save(actor, "dataset-release", release.ref(), 0, release);
		if (current.rollback()!=null) {
			if (current.rollback().isolate()) {
				var old=meta.require(tenant,"dataset-release",item.id()+"@"+current.version(),Release.class);
				var prev=old.body();
				meta.save(actor,"dataset-release",old.id(),old.revision(),new Release(prev.id(),prev.version(),prev.definition(),prev.legacy(),true));
			}
			meta.save(actor,ModelRevisions.KIND,release.ref(),0,
				new ModelRevisions.Receipt(release.version(),current.rollback(),actor.uid(),clock.instant()));
		}
		return meta.save(actor, "dataset", item.id(), item.revision(), new Dataset(approved, approved, release.version(), null, false));
	}

	private static boolean references(Definition d, String id) {
		return id.equals(d.source()) || d.preparation()!=null && d.preparation().uses(id) || d.join() != null && (id.equals(d.join().source()) || d.join().extra().stream().anyMatch(a -> id.equals(a.source())));
	}

	private void ensureUnused(long tenant, String id) {
		if (assets(tenant).stream().map(Asset::body)
			.anyMatch(d -> references(d.draft(), id) || d.published() != null && !d.retired() && references(d.published(), id))
			|| meta.list(tenant, "dataset-release", Release.class).stream().map(Asset::body)
				.anyMatch(r -> !r.retired() && references(r.definition(), id))) throw Metadata.conflict();
	}

	private <T> T inspect(Actor actor, String id, int version, Function<ScopedView, T> read) {
		actor.require("data:preview");
		var d = published(actor, id, version);
		return use(actor, d, table -> read.apply(scoped(actor, d, table)));
	}

	ScopedView scoped(Actor actor, Definition d, Table table) {
		var selected = d.fields().stream().map(f -> table.quote(f.key())).collect(Collectors.joining(","));
		String where = " WHERE " + ScopedView.scope("");
		var params = new java.util.HashMap<>(ScopedView.parameters(actor));
		if ("ledger".equals(source(actor.tenant(), d.source()).binding())) {
			where += " AND batch_id=(SELECT batch_id FROM sales_batch_v WHERE tenant_id=:tenant AND complete=TRUE AND start_day=:start AND end_exclusive=:end)";
			var end = weekEnd();
			params.put("start", end.minusWeeks(2));
			params.put("end", end);
		}
		String statement = "SELECT " + selected + " FROM " + table.name() + where;
		return new ScopedView(table, d.fields(), statement, params);
	}

	ScopedView.Profile profile(Actor actor, String id, int version) {
		actor.require("data:profile");
		return inspect(actor, id, version, view -> view.profile(version));
	}

	Preview preview(Actor actor, String id, int version) {
		return inspect(actor, id, version, Datasets::sample);
	}

	private JoinPreview draftPreview(Actor actor, Definition d) {
		actor.require("data:preview");
		checkDefinition(d);
		if (d.join() == null) throw SalesPlan.invalid();
		return withJoin(actor.tenant(), d, join -> {
			// 校验后的预览与计数共享同一条数据库连接。
			checkFields(d, join.available());
			var params = ScopedView.parameters(actor);
			return executeJoin(join, params, ready ->
				new JoinPreview(sample(scoped(actor, d, ready.table())), ready.summary().get()));
		});
	}

	private static Preview sample(ScopedView view) {
		var rows = view.table().jdbc().query(view.statement() + " LIMIT 20", view.parameters(), (rs, index) -> {
			Map<String, Object> row = new LinkedHashMap<>();
			int pos = 1;
			for (Field f : view.fields()) {
				String value = rs.getString(pos++);
				if (value != null && f.type().equalsIgnoreCase("DECIMAL") && value.matches("-?[0-9.]+[Ee][+-]?[0-9]{1,3}"))
					value = new java.math.BigDecimal(value).toPlainString();
				row.put(f.key(), value != null && value.length() > 200 ? value.substring(0, 200) : value);
			}
			return row;
		});
		return new Preview(view.fields(), rows);
	}
}
