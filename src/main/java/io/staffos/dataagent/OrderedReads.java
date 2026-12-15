package io.staffos.dataagent;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 同键排队者共用下一次读取。发起读库之后到达的请求必须等待更新的一次，完成结果不进入缓存。 */
final class OrderedReads<K,V> {
	record Stats(long requested, long reads, long joined, long timedOut, long failures, int waiting) {}
	private static final class Lane<V> {
		final ReentrantLock gate = new ReentrantLock(true);
		int users;
		CompletableFuture<V> next;
	}
	private final Map<K,Lane<V>> lanes = new HashMap<>();
	private final long timeoutMillis;
	private final LongAdder requested = new LongAdder();
	private final LongAdder reads = new LongAdder();
	private final LongAdder joined = new LongAdder();
	private final LongAdder timedOut = new LongAdder();
	private final LongAdder failures = new LongAdder();

	OrderedReads(long timeoutMillis) {
		this.timeoutMillis = timeoutMillis;
	}

	Stats stats() {
		synchronized (lanes) {
			return new Stats(requested.sum(),reads.sum(),joined.sum(),timedOut.sum(),failures.sum(),
				lanes.values().stream().mapToInt(l -> l.gate.getQueueLength()).sum());
		}
	}

	V read(K key, Supplier<V> load) {
		requested.increment();
		Lane<V> lane;
		CompletableFuture<V> group;
		synchronized (lanes) {
			lane = lanes.computeIfAbsent(key,k -> new Lane<>());
			lane.users++;
			if (lane.next == null) lane.next = new CompletableFuture<>();
			else joined.increment();
			group = lane.next;
		}
		try {
			if (!group.isDone() && lane.gate.tryLock(timeoutMillis,TimeUnit.MILLISECONDS)) {
				try {
					if (!group.isDone()) {
						// 从此刻开始复查者进入下一组，避免误用早于本轮业务查询的批次。
						synchronized (lanes) { lane.next = null; }
						reads.increment();
						try {
							group.complete(load.get());
						} catch (RuntimeException | Error e) {
							failures.increment();
							group.completeExceptionally(e);
						}
					}
				} finally {
					lane.gate.unlock();
				}
			}
			return group.get(0,TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			timedOut.increment();
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		} catch (ExecutionException e) {
			if (e.getCause() instanceof RuntimeException r) throw r;
			if (e.getCause() instanceof Error error) throw error;
			throw new IllegalStateException(e);
		} finally {
			synchronized (lanes) {
				if (--lane.users==0) lanes.remove(key);
			}
		}
	}
}
