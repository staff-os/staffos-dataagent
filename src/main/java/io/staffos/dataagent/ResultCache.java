package io.staffos.dataagent;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.stereotype.Component;

@Component
class ResultCache {
	final LedgerWindow ledger = new LedgerWindow();
	record Key(StaffAccess.Actor actor, Explorer.Query query, Semantics.Release metric, Datasets.Definition dataset, SalesService.Snapshot batch, String generation) {
	}
	private record Entry(Explorer.Result result, long at) {
	}

	private final Map<Key, Entry> entries = new LinkedHashMap<>(128, 0.75f, true);
	private final LongAdder hits = new LongAdder();
	private final LongAdder misses = new LongAdder();

	// 仅缓存已完成且不可变的账本批次和物化版本，每个账号和权限版本使用独立键。
	Explorer.Result lookup(Key key, Supplier<Explorer.Result> run) {
		if (key.batch() == null && key.generation() == null) return run.get();
		synchronized (entries) {
			var prior = entries.get(key);
			if (prior != null && System.nanoTime() - prior.at() < Duration.ofMinutes(5).toNanos()) {
				hits.increment();
				return prior.result();
			}
		}
		misses.increment();
		var result = run.get();
		if (result.rows().size() <= 100) {
			synchronized (entries) {
				entries.put(key, new Entry(result, System.nanoTime()));
				if (entries.size() > 512) entries.remove(entries.keySet().iterator().next());
			}
		}
		return result;
	}

	Map<String, Long> stats() {
		synchronized (entries) {
			var counts = new java.util.HashMap<>(ledger.stats());
			counts.put("entries", (long) entries.size());
			counts.put("hits", hits.sum());
			counts.put("misses", misses.sum());
			return counts;
		}
	}
}
