package io.staffos.dataagent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

import io.staffos.dataagent.Boards.Board;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;

@Service
class Spaces {
	enum Status { PENDING, APPROVED, REJECTED }
	record Link(String board, int revision, Status status, long reviewer, String note) {
	}
	record Project(String name, List<Long> members, List<Long> reviewers, List<Link> links) {
		boolean member(long user) {
			return members.contains(user) || reviewers.contains(user);
		}
	}
	record Change(String id, int revision, String name, List<Long> members, List<Long> reviewers, String action, String board, Integer version) {
	}
	record Decision(String id, int revision, String board, boolean approve, String note) {
	}
	record Work(String id, int revision, String action, Integer version) {
	}
	record Preferences(List<String> favorites, List<String> trash) {
	}
	record Directory(long user, List<Asset<Project>> projects, List<Asset<Board>> personal, List<Asset<Board>> shared, List<Asset<Board>> pending,
		List<String> favorites, List<String> trash, boolean manage, boolean approve, boolean organize) {
	}

	private final Metadata meta;
	private final Semantics semantics;

	Spaces(Metadata meta, Semantics semantics) {
		this.meta = meta;
		this.semantics = semantics;
	}

	private List<Asset<Project>> projects(Actor a) {
		return meta.list(a.tenant(), "project", Project.class).stream()
			.filter(p -> p.owner() == a.uid() || p.body().member(a.uid())).toList();
	}

	private Asset<Preferences> prefs(Actor a) {
		String id = "user-" + a.uid();
		return meta.find(a.tenant(), "prefs", id, Preferences.class)
			.orElse(new Asset<>(id, 0, a.uid(), new Preferences(List.of(), List.of())));
	}

	private boolean trashed(long tenant, long owner, String board) {
		return meta.find(tenant, "prefs", "user-" + owner, Preferences.class).map(p -> p.body().trash().contains(board)).orElse(false);
	}

	private Set<String> allowed(Actor a) {
		a.require("board:read");
		a.require("board:render");
		var lib = semantics.library(a);
		if (!lib.explore()) throw SalesScope.denied();
		return lib.current().stream().map(Semantics.Release::key).collect(Collectors.toSet());
	}

	private static boolean visible(Actor a, Asset<Board> board, Set<String> allowed) {
		return board.body().tiles().stream().allMatch(t -> {
			if (!allowed.contains(t.metric())) return false;
			if (t.bounds() == null) return true;
			var filters = t.bounds().filters();
			return (!filters.containsKey("region") || a.scope().regions().contains(filters.get("region")))
				&& (!filters.containsKey("channel") || a.scope().channels().contains(filters.get("channel")));
		});
	}

	List<Asset<Board>> available(Actor a, List<String> allowed) {
		var personal = meta.personal(a, "board", Board.class);
		var trash = prefs(a).body().trash();
		var permitted = new HashSet<>(allowed);
		var result = new ArrayList<>(personal.stream().filter(b -> !trash.contains(b.id()) && visible(a, b, permitted)).toList());
		if (a.has("space:read")) result.addAll(shared(a, projects(a), new HashSet<>(allowed)));
		return result;
	}

	private List<Asset<Board>> shared(Actor a, List<Asset<Project>> projects, Set<String> allowed) {
		var result = new ArrayList<Asset<Board>>();
		var seen = new HashSet<String>();
		for (var project : projects) {
			if (project.owner() == a.uid()) continue;
			for (var link : project.body().links()) {
				if (link.status() != Status.APPROVED || seen.contains(link.board())) continue;
				var board = meta.find(a.tenant(), "board", link.board(), Board.class);
				if (board.isEmpty() || board.get().owner() != project.owner() || board.get().revision() != link.revision()
					|| trashed(a.tenant(), project.owner(), link.board()) || !visible(a, board.get(), allowed)) continue;
				seen.add(link.board());
				result.add(board.get());
			}
		}
		return result;
	}

	Directory directory(Actor a) {
		a.require("space:read");
		var keys = allowed(a);
		var projects = projects(a);
		var works = meta.personal(a, "board", Board.class).stream().filter(b -> visible(a, b, keys)).toList();
		var prefs = prefs(a).body();
		var shown = new ArrayList<Asset<Project>>();
		var pending = new ArrayList<Asset<Board>>();
		for (var project : projects) {
			var p = project.body();
			if (a.has("space:approve") && p.reviewers().contains(a.uid())) {
				for (Link l : p.links()) if (l.status() == Status.PENDING)
					meta.find(a.tenant(), "board", l.board(), Board.class)
						.filter(b -> b.owner() == project.owner() && b.revision() == l.revision() && visible(a, b, keys))
						.ifPresent(pending::add);
			}
			if (project.owner() == a.uid() || p.reviewers().contains(a.uid()) && a.has("space:approve")) shown.add(project);
			else shown.add(new Asset<>(project.id(), project.revision(), project.owner(), new Project(p.name(), List.of(), List.of(),
				p.links().stream().filter(l -> l.status() == Status.APPROVED).map(l -> new Link(l.board(), l.revision(), l.status(), 0, "")).toList())));
		}
		return new Directory(a.uid(), shown, works, shared(a, projects, keys), pending, prefs.favorites(), prefs.trash(), a.has("space:manage"),
			a.has("space:approve"), a.has("work:organize"));
	}

	private static void members(List<Long> users, long owner) {
		if (users == null || users.size() > 100 || users.stream().distinct().count() != users.size()
			|| users.stream().anyMatch(u -> u == null || u <= 0 || u == owner)) throw SalesPlan.invalid();
	}

	private Asset<Board> version(Actor a, String id, long owner, Integer revision) {
		var b = meta.require(a.tenant(), "board", id, Board.class);
		if (b.owner() != owner || !visible(a, b, allowed(a))) throw SalesScope.denied();
		if (!Objects.equals(revision, b.revision()) || trashed(a.tenant(), owner, id)) throw Metadata.conflict();
		return b;
	}

	Asset<Project> change(Actor a, Change c) {
		a.require("space:read");
		a.require("space:manage");
		allowed(a);
		meta.lockCatalog(a.tenant());
		var previous = c.id() == null ? null : meta.require(a.tenant(), "project", c.id(), Project.class);
		if (previous != null && previous.owner() != a.uid()) throw SalesScope.denied();
		Project next;
		if ("save".equals(c.action())) {
			if (!Datasets.label(c.name())) throw SalesPlan.invalid();
			members(c.members(), a.uid());
			members(c.reviewers(), a.uid());
			if (c.members().stream().anyMatch(c.reviewers()::contains)) throw SalesPlan.invalid();
			var links = previous == null ? List.<Link>of() : previous.body().links();
			// 扩大成员范围必须重新审批，移除成员即时撤销其访问。
			if (previous != null) {
				var p = previous.body();
				if (!p.members().containsAll(c.members()) || !p.reviewers().containsAll(c.reviewers()))
					links = links.stream().map(l -> new Link(l.board(), l.revision(), Status.PENDING, 0, "")).toList();
			}
			next = new Project(c.name(), c.members(), c.reviewers(), links);
		} else {
			if (previous == null || c.board() == null) throw SalesPlan.invalid();
			var p = previous.body();
			var links = new ArrayList<>(p.links());
			links.removeIf(l -> l.board().equals(c.board()));
			if ("submit".equals(c.action())) {
				if (p.reviewers().isEmpty() || links.size() >= 30) throw SalesPlan.invalid();
				version(a, c.board(), a.uid(), c.version());
				links.add(new Link(c.board(), c.version(), Status.PENDING, 0, ""));
			} else if (!"revoke".equals(c.action())) throw SalesPlan.invalid();
			next = new Project(p.name(), p.members(), p.reviewers(), links);
		}
		return meta.save(a, "project", c.id(), c.revision(), next);
	}

	Asset<Project> review(Actor a, Decision d) {
		a.require("space:read");
		a.require("space:approve");
		meta.lockCatalog(a.tenant());
		var project = meta.require(a.tenant(), "project", d.id(), Project.class);
		var p = project.body();
		if (project.owner() == a.uid() || !p.reviewers().contains(a.uid())) throw SalesScope.denied();
		if (d.note() == null || d.note().isBlank() || d.note().length() > 240) throw SalesPlan.invalid();
		var old = p.links().stream().filter(l -> l.board().equals(d.board()) && l.status() == Status.PENDING).findFirst().orElseThrow(Metadata::conflict);
		if (d.approve()) version(a, old.board(), project.owner(), old.revision());
		var links = new ArrayList<>(p.links());
		links.set(links.indexOf(old), new Link(old.board(), old.revision(), d.approve() ? Status.APPROVED : Status.REJECTED, a.uid(), d.note()));
		return meta.save(a, "project", d.id(), d.revision(), new Project(p.name(), p.members(), p.reviewers(), links));
	}

	Object organize(Actor a, Work w) {
		a.require("work:organize");
		meta.lockCatalog(a.tenant());
		var dir = directory(a);
		var saved = prefs(a);
		var favorites = new HashSet<>(saved.body().favorites());
		var trash = new HashSet<>(saved.body().trash());
		var own = dir.personal().stream().filter(b -> b.id().equals(w.id())).findFirst();
		if ("favorite".equals(w.action())) {
			if (own.isEmpty() && dir.shared().stream().noneMatch(b -> b.id().equals(w.id()))) throw SalesScope.denied();
			if (!favorites.remove(w.id())) favorites.add(w.id());
		} else {
			var board = own.orElseThrow(SalesScope::denied);
			if (board.revision() != w.revision()) throw Metadata.conflict();
			if ("history".equals(w.action())) {
				var keys = allowed(a);
				return meta.history(a, "board", w.id(), Board.class).stream().filter(b -> visible(a, b, keys)).toList();
			}
			if ("restore".equals(w.action())) {
				a.require("board:edit");
				var old = meta.history(a, "board", w.id(), Board.class).stream().filter(b -> Objects.equals(b.revision(), w.version()))
					.findFirst().orElseThrow(SalesScope::denied);
				if (!visible(a, old, allowed(a))) throw SalesScope.denied();
				return meta.save(a, "board", w.id(), w.revision(), old.body());
			}
			if ("trash".equals(w.action())) {
				trash.add(w.id());
				favorites.remove(w.id());
				// 更新作品版本以永久失效之前的分享。
				meta.save(a, "board", w.id(), w.revision(), board.body());
			} else if ("recover".equals(w.action())) trash.remove(w.id());
			else throw SalesPlan.invalid();
		}
		return meta.save(a, "prefs", saved.id(), saved.revision(), new Preferences(List.copyOf(favorites), List.copyOf(trash)));
	}
}
