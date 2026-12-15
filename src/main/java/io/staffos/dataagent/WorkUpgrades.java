package io.staffos.dataagent;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.Semantics.Release;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.UpgradeMapping.Step;

/** 作者逐件升级作品。候选、试算和确认都从元数据重建方案，不信任客户端提供的口径或结果。 */
@Service
class WorkUpgrades {
	enum Kind {
		BOARD("board",Boards.Board.class,"board:read","board:render","board:preview","board:edit"),
		STUDY("study",Studies.Notebook.class,"study:read","study:run","study:edit"),
		SUBSCRIPTION("subscription",Reports.Subscription.class,"report:read","report:run","report:subscribe");

		private final String key;
		private final Class<?> type;
		private final List<String> permissions;

		Kind(String key, Class<?> type, String... permissions) {
			this.key = key;
			this.type = type;
			this.permissions = List.of(permissions);
		}

		boolean allowed(Actor actor) {
			return permissions.stream().allMatch(actor::has);
		}
	}

	record Candidate(Kind kind, String id, int revision, String title, List<UpgradeMapping.Change> changes,
			int projects, boolean ready, boolean stopped) {}
	record Page(List<Candidate> items, boolean next, int page, List<Kind> allowed) {}
	record Command(String id, int revision, String action, String proof, Boolean acknowledgeSharing) {}
	record Reading(String part, String original, String value, String delta, String unit, int groups, String batch,
			String reason, java.time.LocalDate start, java.time.LocalDate end) {}
	record Trial(Candidate work, List<Reading> readings, String proof, Integer savedRevision) {}
	private record Context(UpgradeMapping mapping, Set<String> trash, List<Asset<Spaces.Project>> projects) {}
	private record Plan(Asset<?> asset, Candidate work, List<Step> steps, List<String> projects) {}
	private static final int SIZE = 50;

	private final Metadata meta;
	private final Semantics semantics;
	private final Explorer explorer;
	private final Boards boards;
	private final Reports reports;
	private final ObjectMapper mapper;
	private final Clock clock;
	private final PreviewTickets tickets;

	WorkUpgrades(Metadata meta, Semantics semantics, Explorer explorer, Boards boards, Reports reports,
			ObjectMapper mapper, Clock clock) {
		this.meta = meta;
		this.semantics = semantics;
		this.explorer = explorer;
		this.boards = boards;
		this.reports = reports;
		this.mapper = mapper;
		this.clock = clock;
		this.tickets = new PreviewTickets(clock);
	}

	private Context context(Actor actor, boolean boards) {
		var inventory = semantics.inventory(actor);
		var lib = inventory.library();
		if (!lib.explore()) throw SalesScope.denied();
		var current = lib.current().stream().collect(Collectors.toMap(Release::code,r -> r));
		var executable = lib.executable().map(Release::key).collect(Collectors.toSet());
		var mapping = new UpgradeMapping(actor,inventory.visible(),inventory.history(),current,executable);
		if (!boards) return new Context(mapping,Set.of(),List.of());
		var trash = meta.find(actor.tenant(),"prefs","user-"+actor.uid(),Spaces.Preferences.class)
			.map(p -> Set.copyOf(p.body().trash())).orElse(Set.of());
		var projects = meta.list(actor.tenant(),"project",Spaces.Project.class).stream()
			.filter(p -> p.owner()==actor.uid()).toList();
		return new Context(mapping,trash,projects);
	}

	Page list(Actor actor, int page) {
		if (page<0 || page>100000) throw SalesPlan.invalid();
		var kinds = java.util.Arrays.stream(Kind.values()).filter(k -> k.allowed(actor)).toList();
		var context = context(actor,kinds.contains(Kind.BOARD));
		var items = new ArrayList<Candidate>();
		boolean next = false;
		for (var kind : kinds) {
			var assets = meta.workPage(actor,kind.key,kind.type,page*SIZE,SIZE+1);
			next |= assets.size()>SIZE;
			for (var asset : assets.stream().limit(SIZE).toList()) {
				try {
					var candidate = plan(context,kind,asset).work();
					if (candidate.stopped() || candidate.changes().stream().anyMatch(UpgradeMapping.Change::changed))
						items.add(candidate);
				} catch (ResponseStatusException e) {
					// 撤权或条件已不可见时，连作品标题也不返回。
					if (e.getStatusCode().value()!=400 && e.getStatusCode().value()!=403) throw e;
				}
			}
		}
		items.sort(java.util.Comparator.comparing(Candidate::stopped).reversed().thenComparing(Candidate::title));
		return new Page(items,next,page,kinds);
	}

	private Plan plan(Context context, Kind kind, Asset<?> asset) {
		var mapping = context.mapping();
		if (asset.owner()!=mapping.actor().uid()) throw SalesScope.denied();
		var steps = new ArrayList<Step>();
		var shares = new ArrayList<String>();
		String title;
		if (asset.body() instanceof Boards.Board board) {
			if (context.trash().contains(asset.id())) throw SalesScope.denied();
			title = board.title();
			for (var tile : board.tiles()) steps.add(mapping.step(tile.title(),boards.query(tile,Map.of(),false,null)));
			for (var p : context.projects()) {
				if (p.body().links().stream().anyMatch(l -> l.board().equals(asset.id()) && l.revision()==asset.revision()
						&& l.status()!=Spaces.Status.REJECTED)) shares.add(p.id()+"@"+p.revision());
			}
			shares.sort(String::compareTo);
		} else if (asset.body() instanceof Studies.Notebook notebook) {
			title = notebook.title();
			for (var step : notebook.steps()) steps.add(mapping.step("步骤 "+(steps.size()+1),step.query()));
		} else if (asset.body() instanceof Reports.Subscription subscription) {
			title = subscription.template().title();
			steps.add(mapping.step(subscription.enabled() ? "已启用 · "+subscription.hour()+" 时" : "已暂停",
				reports.query(subscription.template())));
		} else throw SalesScope.denied();
		var changes = steps.stream().map(Step::change).toList();
		boolean ready = changes.stream().anyMatch(UpgradeMapping.Change::changed) && steps.stream().allMatch(s -> s.replacement()!=null);
		var work = new Candidate(kind,asset.id(),asset.revision(),title,changes,shares.size(),ready,
			changes.stream().anyMatch(UpgradeMapping.Change::stopped));
		return new Plan(asset,work,steps,shares);
	}

	private Plan resolve(Actor actor, Kind kind, Command command) {
		var asset = meta.require(actor.tenant(),kind.key,command.id(),kind.type);
		if (asset.owner()!=actor.uid()) throw SalesScope.denied();
		if (asset.revision()!=command.revision()) throw Metadata.conflict();
		var proposed = plan(context(actor,kind==Kind.BOARD),kind,asset);
		if (!proposed.work().ready()) throw Metadata.conflict();
		return proposed;
	}

	Trial run(Actor actor, Kind kind, Command command, Runnable recheck) {
		if (!kind.allowed(actor)) throw SalesScope.denied();
		boolean apply = "apply".equals(command.action());
		if (command.id()==null || command.id().isBlank() || command.id().length()>100 || command.revision()<1
			|| (!apply && !"trial".equals(command.action())) || apply!=(command.proof()!=null)
			|| apply && !command.proof().matches("[a-f0-9-]{36}")
			|| !apply && command.acknowledgeSharing()!=null) throw SalesPlan.invalid();
		var plan = resolve(actor,kind,command);
		if (apply && !plan.projects().isEmpty() && !Boolean.TRUE.equals(command.acknowledgeSharing())) throw SalesPlan.invalid();
		var readings = new ArrayList<Reading>();
		var comparisons = new ArrayList<Explorer.Comparison>();
		var batches = new TreeSet<String>();
		for (var step : plan.steps()) {
			var result = explorer.compareWork(actor,step.replacement(),step.compare() ? step.original() : null,step.reason());
			if (result.draft().batch()!=null) batches.add(result.draft().batch());
			if (kind==Kind.BOARD && batches.size()>1) throw Metadata.conflict();
			comparisons.add(result);
			readings.add(read(step.change().part(),result));
		}
		// 逐分组数值、账本批次、方案和授权共同参与校验，元数据库只保存作品定义，不记录结果明细。
		var fingerprint = PreviewTickets.sha(mapper.writeValueAsBytes(List.of(actor.scope(),new TreeSet<>(actor.codes()),
			actor.datasets(),new TreeMap<>(actor.modelFields()),actor.steward(),plan,comparisons)));
		if (!apply) {
			if (!plan.equals(resolve(actor,kind,command))) throw Metadata.conflict();
			recheck.run();
			return new Trial(plan.work(),readings,tickets.issue(actor,fingerprint),null);
		}
		// 取数期间不占用目录写锁。持锁后重查作品、回收站、项目审批和最新发布版本。
		return meta.atomic(() -> {
			meta.lockCatalog(actor.tenant());
			if (!plan.equals(resolve(actor,kind,command))) throw Metadata.conflict();
			recheck.run();
			tickets.consume(actor,command.proof(),fingerprint);
			Object value = replacement(plan,readings);
			var saved = meta.save(actor,kind.key,command.id(),command.revision(),value);
			return new Trial(plan.work(),readings,null,saved.revision());
		});
	}

	private static Reading read(String part, Explorer.Comparison result) {
		var current = result.draft();
		var old = result.published()==null ? null : result.published().total().value();
		var value = current.total().value();
		return new Reading(part,amount(old),amount(value),old==null || value==null ? null : amount(value.subtract(old)),
			current.metric().spec().unit(),current.rows().size(),current.batch(),result.reason(),
			current.query().start(),current.query().end());
	}

	private static String amount(BigDecimal value) {
		return value==null ? null : value.stripTrailingZeros().toPlainString();
	}

	private Object replacement(Plan plan, List<Reading> readings) {
		var original = plan.asset().body();
		if (original instanceof Boards.Board board) {
			var tiles = new ArrayList<Boards.Tile>();
			for (var t : board.tiles()) {
				var next = plan.steps().get(tiles.size()).replacement();
				var bounds = t.bounds()==null ? null : new Boards.Bounds(t.bounds().start(),t.bounds().end(),next.filters());
				tiles.add(new Boards.Tile(t.title(),next.metric(),t.chart(),next.groups(),t.window(),next.time(),t.compare(),t.wide(),bounds,t.box()));
			}
			return new Boards.Board(board.title(),tiles);
		}
		if (original instanceof Studies.Notebook notebook) {
			var steps = new ArrayList<Studies.Step>();
			for (var s : notebook.steps()) {
				int index = steps.size();
				steps.add(new Studies.Step(plan.steps().get(index).replacement(),s.chart(),s.parent(),readings.get(index).batch()));
			}
			return new Studies.Notebook(notebook.title(),steps,clock.instant());
		}
		if (original instanceof Reports.Subscription subscription) {
			var t = subscription.template();
			var next = plan.steps().get(0).replacement();
			var template = new Reports.Template(t.title(),next.metric(),next.groups().get(0),next.time(),t.cycle(),t.threshold(),next.filters());
			return new Reports.Subscription(template,subscription.enabled(),subscription.hour());
		}
		throw SalesScope.denied();
	}
}
