
package io.staffos.dataagent;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

import org.springframework.stereotype.Service;

import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;
import io.staffos.dataagent.StaffAccess.Principal;

@Service
class Requests {
	enum State {
		PENDING, APPROVED, REJECTED, CANCELLED
	}

	record Item(String purpose, State state, Instant changed) {
	}

	record Change(String id, int revision, String purpose) {
	}

	record Inbox(List<Asset<Item>> items, boolean submit) {
	}

	private final Metadata meta;

	Requests(Metadata meta) {
		this.meta = meta;
	}

	Inbox mine(Principal p) {
		p.require("request:read");
		return new Inbox(meta.personal(p.tenant(), p.uid(), "request", Item.class), p.codes().contains("analytics:request:submit"));
	}

	Asset<Item> change(Principal p, Change change) {
		p.require("request:read");
		p.require("request:submit");
		meta.lockCatalog(p.tenant());
		if (change.id() != null) {
			var asset = pending(meta, p.tenant(), change.id(), change.revision());
			if (asset.owner() != p.uid()) throw SalesScope.denied();
			return meta.request(p, asset.id(), asset.revision(), new Item(asset.body().purpose(), State.CANCELLED, Instant.now()));
		}
		if (change.revision() != 0 || !Datasets.label(change.purpose())) throw SalesPlan.invalid();
		var old = mine(p).items().stream().filter(a -> a.body().state() == State.PENDING && Objects.equals(a.body().purpose(), change.purpose())).findFirst();
		return old.orElseGet(() -> meta.request(p, null, 0, new Item(change.purpose(), State.PENDING, Instant.now())));
	}

	List<Asset<Item>> inbox(Actor a) {
		a.manage("request:review");
		a.manage("access:manage");
		return meta.list(a.tenant(), "request", Item.class).stream().filter(i -> i.owner() != a.uid() && i.body().state() == State.PENDING).toList();
	}

	private static Asset<Item> pending(Metadata meta, long tenant, String id, int revision) {
		var asset = meta.require(tenant, "request", id, Item.class);
		if (asset.revision() != revision || asset.body().state() != State.PENDING) throw Metadata.conflict();
		return asset;
	}

	Asset<Item> reject(Actor a, Change change) {
		a.require("request:reject");
		a.manage("request:review");
		a.manage("access:manage");
		meta.lockCatalog(a.tenant());
		var asset = pending(meta, a.tenant(), change.id(), change.revision());
		if (asset.owner() == a.uid()) throw SalesScope.denied();
		return meta.save(a, "request", asset.id(), asset.revision(), new Item(asset.body().purpose(), State.REJECTED, Instant.now()));
	}

	// 与授权写入共用事务，成员、审批人和请求版本都必须一致。
	static Asset<Item> checkApproval(Metadata meta, Actor a, String id, int revision, long member) {
		var asset = pending(meta, a.tenant(), id, revision);
		if (asset.owner() == a.uid() || asset.owner() != member) throw SalesScope.denied();
		return asset;
	}

	static void approve(Metadata meta, Actor a, String id, int revision, long member) {
		var asset = checkApproval(meta,a,id,revision,member);
		meta.save(a, "request", id, revision, new Item(asset.body().purpose(), State.APPROVED, Instant.now()));
	}
}
