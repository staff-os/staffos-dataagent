package io.staffos.dataagent;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Service;
import io.staffos.dataagent.Explorer.Compare;
import io.staffos.dataagent.Explorer.Query;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;

@Service
class Boards {
	enum Chart { BAR, LINE, PIE, PIVOT, TABLE, NUMBER }
	enum Window { WEEK, MONTH, ALL, FIXED }
	record Bounds(LocalDate start, LocalDate end, Map<String, String> filters) {
	}
	enum Accent { JADE, BLUE, AMBER, SLATE }
	record Box(int x, int y, int width, int height, Accent accent, String note, boolean locked) {
		void check() {
			if (width < 6 || width > 24 || height < 10 || height > 48 || x < 0 || x > 24 - width || y < 0 || y > 256 - height
				|| accent == null || note == null || note.length() > 140 || note.chars().anyMatch(Character::isISOControl))
				throw SalesPlan.invalid();
		}

		boolean overlaps(Box other) {
			return x < other.x + other.width && other.x < x + width && y < other.y + other.height && other.y < y + height;
		}
	}
	record Tile(String title, String metric, Chart chart, List<String> groups, Window window, String time, Compare compare, boolean wide, Bounds bounds,
		@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Box box) {
	}
	record Board(String title, List<Tile> tiles) {
	}
	record Save(String id, int revision, Board board) {
	}
	record Render(String id, int revision, Map<String, String> filters, Integer drill, String dimension) {
	}
	record Directory(List<Asset<Board>> boards, boolean edit, List<String> editable) {
	}

	private final Metadata meta;
	private final Semantics semantics;
	private final Datasets datasets;
	private final Explorer explorer;

	private final Spaces spaces;

	Boards(Spaces spaces, Metadata meta, Semantics semantics, Datasets datasets, Explorer explorer) {
		this.spaces = spaces;
		this.meta = meta;
		this.semantics = semantics;
		this.datasets = datasets;
		this.explorer = explorer;
	}

	private static Tile sale(String title, String metric, Chart chart, String... keys) {
		return new Tile(title, metric, chart, List.of(keys), Window.WEEK, "posted_day", Compare.PREVIOUS, chart == Chart.PIVOT, null, null);
	}

	private static final List<Asset<Board>> EXAMPLES = List.of(
		new Asset<>("overview", 1, 0, new Board("销售概览", List.of(
			sale("区域净销售额", "NET@2", Chart.BAR, "region"), sale("每日实收", "PAID@1", Chart.LINE, "posted_day"),
			sale("区域与渠道净额", "NET@2", Chart.PIVOT, "region", "channel")))),
		new Asset<>("returns", 1, 0, new Board("退款分析", List.of(
			sale("退款总额", "REFUND@1", Chart.NUMBER), sale("渠道退款笔数", "RETURN_COUNT@1", Chart.PIE, "channel"),
			sale("各区域退款金额占比", "RETURN_RATE@1", Chart.TABLE, "region")))));

	Directory directory(Actor actor) {
		actor.require("board:read");
		actor.require("board:render");
		var lib = semantics.library(actor);
		if (!lib.explore()) throw SalesScope.denied();
		var allowed = lib.executable().map(Semantics.Release::key).toList();
		var list = new ArrayList<>(EXAMPLES);
		list.addAll(spaces.available(actor, allowed));
		list.removeIf(a -> a.body().tiles().stream().anyMatch(t -> !allowed.contains(t.metric())));
		return new Directory(list, actor.has("board:edit"), list.stream().filter(b -> b.owner() == actor.uid() && !EXAMPLES.contains(b)).map(Asset::id).toList());
	}

	private static void validate(Board b) {
		if (b == null || !Datasets.label(b.title()) || b.tiles() == null || b.tiles().isEmpty() || b.tiles().size() > 8) throw SalesPlan.invalid();
		var layout = new ArrayList<Box>();
		for (Tile t : b.tiles()) {
			if (t != null && t.box() != null) {
				t.box().check();
				if (layout.stream().anyMatch(t.box()::overlaps)) throw SalesPlan.invalid();
				layout.add(t.box());
			}
			if (t == null || !Datasets.label(t.title()) || t.groups() == null || t.metric() == null || t.chart() == null
				|| t.window() == null || t.compare() == null || t.groups().stream().anyMatch(Objects::isNull)
				|| t.window() == Window.ALL && (t.time() != null || t.compare() != Compare.NONE)
				|| t.window() != Window.ALL && t.time() == null) throw SalesPlan.invalid();
			var bounds = t.bounds();
			if (t.window() == Window.FIXED && (bounds == null || bounds.start() == null || bounds.end() == null)) throw SalesPlan.invalid();
			if (bounds != null && (bounds.filters() == null || t.window() != Window.FIXED && (bounds.start() != null || bounds.end() != null)))
				throw SalesPlan.invalid();
			int size = t.groups().size();
			boolean valid = switch (t.chart()) {
				case PIVOT -> size == 2;
				case NUMBER -> size == 0;
				case TABLE -> size <= 2;
				default -> size == 1;
			};
			if (!valid) throw SalesPlan.invalid();
		}
		if (!layout.isEmpty() && layout.size() != b.tiles().size()) throw SalesPlan.invalid();
	}

	List<Explorer.Result> preview(Actor actor, Board board) {
		actor.require("board:preview");
		actor.require("board:edit");
		directory(actor);
		validate(board);
		return evaluate(actor, board, Map.of(), null, null);
	}

	Asset<Board> save(Actor actor, Save save) {
		actor.require("board:edit");
		var dir = directory(actor);
		if (save.id() != null && dir.boards().stream().noneMatch(a -> a.id().equals(save.id()) && a.owner() == actor.uid()
			&& EXAMPLES.stream().noneMatch(x -> x.id().equals(a.id())))) throw SalesScope.denied();
		validate(save.board());
		evaluate(actor, save.board(), Map.of(), null, null);
		return meta.save(actor, "board", save.id(), save.revision(), save.board());
	}

	List<Explorer.Result> render(Actor actor, Render request) {
		var asset = directory(actor).boards().stream().filter(a -> a.id().equals(request.id())).findFirst().orElseThrow(SalesScope::denied);
		if (asset.revision() != request.revision()) throw Metadata.conflict();
		var filters = request.filters();
		if (filters == null || !List.of("region","channel").containsAll(filters.keySet())) throw SalesPlan.invalid();
		var results = evaluate(actor, asset.body(), filters, request.drill(), request.dimension());
		if (directory(actor).boards().stream().noneMatch(b -> b.id().equals(asset.id()) && b.revision() == asset.revision())) throw SalesScope.denied();
		return results;
	}

	private List<Explorer.Result> evaluate(Actor actor, Board board, Map<String, String> filters, Integer drill, String dimension) {
		if (drill != null && (drill < 0 || drill >= board.tiles().size() || dimension == null)) throw SalesPlan.invalid();
		var results = new ArrayList<Explorer.Result>();
		String batch = null;
		for (var tile : board.tiles()) {
			var query = query(tile, filters, drill != null && drill == results.size(), dimension);
			var result = explorer.run(actor, query);
			if (result.batch() != null) {
				if (batch != null && !result.batch().equals(batch)) throw Metadata.conflict();
				batch = result.batch();
			}
			results.add(result);
		}
		return results;
	}

	// 作品升级和看板渲染使用相同的窗口、固定条件和联动规则。
	Query query(Tile tile, Map<String,String> filters, boolean drill, String dimension) {
		LocalDate end = switch (tile.window()) {
			case WEEK -> datasets.weekEnd();
			case MONTH -> datasets.today().withDayOfMonth(1);
			case FIXED -> tile.bounds().end();
			case ALL -> null;
		};
		LocalDate start = switch (tile.window()) {
			case FIXED -> tile.bounds().start();
			case WEEK -> end.minusWeeks(1);
			case MONTH -> end.minusMonths(1);
			case ALL -> null;
		};
		// 联动只允许收窄组件筛选。冲突时要求先清除联动，避免丢失原分析条件。
		var merged = new java.util.LinkedHashMap<String, String>();
		if (tile.bounds() != null) merged.putAll(tile.bounds().filters());
		for (var entry : filters.entrySet()) {
			String fixed = merged.putIfAbsent(entry.getKey(), entry.getValue());
			if (fixed != null && !fixed.equals(entry.getValue())) throw SalesPlan.invalid();
		}
		var groups = drill ? List.of(dimension) : tile.groups();
		return new Query(tile.metric(), groups, merged, tile.time(), start, end, tile.compare());
	}
}
