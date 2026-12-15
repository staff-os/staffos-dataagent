package io.staffos.dataagent;

import java.time.Clock;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Datasets.Command;
import io.staffos.dataagent.Datasets.ConnectionCheck;
import io.staffos.dataagent.Datasets.Source;
import io.staffos.dataagent.Metadata.Asset;
import io.staffos.dataagent.StaffAccess.Actor;

@Service
class Credentials {
	static final String KIND = "credential-event";
	record Event(int sourceRevision, String operation) {}

	private final Metadata meta;
	private final DirectConnections direct;
	private final Warehouse warehouse;
	private final ExternalPools pools;
	private final Clock clock;

	Credentials(Metadata meta, DirectConnections direct, Warehouse warehouse, ExternalPools pools, Clock clock) {
		this.meta = meta;
		this.direct = direct;
		this.warehouse = warehouse;
		this.pools = pools;
		this.clock = clock;
	}

	static void log(Metadata meta, Actor actor, Asset<Source> saved, String operation) {
		var previous = meta.find(actor.tenant(), KIND, saved.id(), Event.class);
		meta.save(actor, KIND, saved.id(), previous.map(Asset::revision).orElse(0), new Event(saved.revision(), operation));
	}

	Object handle(Actor actor, Command cmd, Runnable confirm) {
		actor.manage("data:manage");
		if (cmd.direct() == null || cmd.direct().settings() != null || cmd.direct().password() == null
			|| cmd.direct().password().isEmpty() || cmd.id() == null || cmd.revision() < 1) throw SalesPlan.invalid();
		var current = meta.require(actor.tenant(), "source", cmd.id(), Source.class);
		var binding = current.body().binding();
		if (!DirectConnections.isBinding(binding)) throw SalesScope.denied();
		if (current.revision() != cmd.revision()) throw Metadata.conflict();
		// 地址、账号、TLS 和视图始终来自当前记录，只接收候选口令，强制新建物理连接测试。
		var settings = direct.settings(actor.tenant(), binding);
		var candidate = direct.prepare(actor.tenant(), binding, new DirectConnections.Input(settings, cmd.direct().password()), true);
		try {
			warehouse.probe(candidate.spec());
		} catch (ResponseStatusException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
		boolean rotate = "rotateCredential".equals(cmd.action());
		var check = new ConnectionCheck(binding, current.revision() + (rotate ? 1 : 0), Datasets.CheckState.READY, clock.instant());
		if (!rotate) {
			confirm.run();
			return check;
		}
		return meta.atomic(() -> {
			meta.lockCatalog(actor.tenant());
			if (!current.equals(meta.require(actor.tenant(), "source", cmd.id(), Source.class))) throw Metadata.conflict();
			direct.save(actor, candidate, true);
			var saved = meta.save(actor, "source", current.id(), current.revision(), current.body());
			log(meta, actor, saved, "ROTATE");
			var previous = meta.find(actor.tenant(), "source-check", cmd.id(), ConnectionCheck.class);
			meta.save(actor, "source-check", cmd.id(), previous.map(Asset::revision).orElse(0), check);
			meta.find(actor.tenant(), SourceWatch.KIND, saved.id(), SourceWatch.Watch.class)
				.filter(item -> item.body().sourceRevision() == current.revision()).ifPresent(item -> {
					var old = item.body();
					meta.save(actor, SourceWatch.KIND, saved.id(), item.revision(),
						new SourceWatch.Watch(saved.revision(), old.minutes(), old.next(), old.baseline(), old.latest(),
							old.synced(), old.changes(), old.failures()));
				});
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override public void afterCommit() { pools.retire(actor.tenant(), binding); }
			});
			confirm.run();
			return saved;
		});
	}
}
