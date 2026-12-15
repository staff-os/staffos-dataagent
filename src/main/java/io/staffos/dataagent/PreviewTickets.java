package io.staffos.dataagent;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.UUID;

import io.staffos.dataagent.StaffAccess.Actor;

/** 每个业务场景使用独立的短期预检凭证，内存只保存摘要和归属，重启后必须重新预检。 */
final class PreviewTickets {
	private record Ticket(long tenant, long user, String fingerprint, Instant expires) {}
	private final LinkedHashMap<String, Ticket> tickets = new LinkedHashMap<>();
	private final Clock clock;

	PreviewTickets(Clock clock) { this.clock = clock; }

	static String sha(byte[] data) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	synchronized String issue(Actor actor, String fingerprint) {
		var now = clock.instant();
		tickets.values().removeIf(t -> !t.expires().isAfter(now));
		var own = tickets.entrySet().stream().filter(e -> e.getValue().user() == actor.uid()
			&& e.getValue().tenant() == actor.tenant()).toList();
		if (own.size() >= 8) tickets.remove(own.get(0).getKey());
		if (tickets.size() >= 256) tickets.remove(tickets.keySet().iterator().next());
		String key = UUID.randomUUID().toString();
		tickets.put(key, new Ticket(actor.tenant(), actor.uid(), fingerprint, now.plusSeconds(600)));
		return key;
	}

	synchronized void consume(Actor actor, String proof, String fingerprint) {
		var ticket = tickets.get(proof);
		if (ticket == null || ticket.user() != actor.uid() || ticket.tenant() != actor.tenant()
			|| !ticket.expires().isAfter(clock.instant()) || !ticket.fingerprint().equals(fingerprint))
			throw Metadata.conflict();
		tickets.remove(proof);
	}
}
