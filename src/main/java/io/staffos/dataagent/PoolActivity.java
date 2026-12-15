package io.staffos.dataagent;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.ToLongFunction;

/** 每个活动连接池独立持有有限样本。只记录等待和持有时长，不记录 SQL、具体账号或异常内容。 */
final class PoolActivity {
	enum Outcome { COMPLETE, SATURATED, ACQUIRE_FAILED, TIMEOUT, CANCELLED, REJECTED, FAILED }
	record Event(Instant at, Outcome outcome, long acquireMillis, Long heldMillis) {}
	record Window(int samples, int borrowed, long waitP95, long heldP95, int failures, int saturated,
			int timeouts, int cancelled, int rejected, List<Event> recent) {}

	private final ArrayDeque<Event> events = new ArrayDeque<>();

	synchronized void add(Instant at, Outcome result, long wait, Long held) {
		expire(at);
		if (events.size()>=256) events.removeFirst();
		events.addLast(new Event(at,result,TimeUnit.NANOSECONDS.toMillis(wait),
			held==null ? null : TimeUnit.NANOSECONDS.toMillis(held)));
	}

	private void expire(Instant now) {
		var from = now.minusSeconds(900);
		while (!events.isEmpty() && events.getFirst().at().isBefore(from)) events.removeFirst();
	}

	static Outcome outcome(Throwable error) {
		if (error instanceof java.util.concurrent.CancellationException
			|| QueryControl.ACTIVE.get()!=null && QueryControl.ACTIVE.get().cancelled()) return Outcome.CANCELLED;
		Throwable cause = error;
		for (int i=0; i<10 && cause!=null; i++,cause=cause.getCause()) {
			if (cause instanceof java.sql.SQLTimeoutException || cause instanceof org.springframework.dao.QueryTimeoutException
				|| cause instanceof java.net.SocketTimeoutException) return Outcome.TIMEOUT;
		}
		if (error instanceof org.springframework.web.server.ResponseStatusException status && status.getStatusCode().is4xxClientError())
			return Outcome.REJECTED;
		return Outcome.FAILED;
	}

	private static long p95(List<Event> rows, ToLongFunction<Event> mapper) {
		if (rows.isEmpty()) return 0;
		var sorted = rows.stream().mapToLong(mapper).sorted().toArray();
		return sorted[(sorted.length*95+99)/100-1];
	}

	private int count(Outcome outcome) {
		return (int) events.stream().filter(s->s.outcome()==outcome).count();
	}

	synchronized Window snapshot(Instant now) {
		expire(now);
		var borrowed = events.stream().filter(s->s.heldMillis()!=null).toList();
		var attempted = events.stream().filter(s->s.outcome()!=Outcome.SATURATED).toList();
		var recent = events.stream().sorted(Comparator.comparing(Event::at).reversed()).limit(8).toList();
		return new Window(events.size(),borrowed.size(),p95(attempted,Event::acquireMillis),p95(borrowed,Event::heldMillis),
			count(Outcome.ACQUIRE_FAILED)+count(Outcome.FAILED),count(Outcome.SATURATED),count(Outcome.TIMEOUT),
			count(Outcome.CANCELLED),count(Outcome.REJECTED),recent);
	}
}
