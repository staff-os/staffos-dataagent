package io.staffos.dataagent;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Warehouse.Field;

/** 账本连接总数不变。并发明细读取需先排队，给查询前后的结构及批次复核留足空间。 */
@Component
class LedgerCapacity {
	record Batch(long tenant, LocalDate end) {}
	record Stats(OrderedReads.Stats schema, OrderedReads.Stats batch, int limit, int active, int peak, int waiting,
			long timedOut, long unavailable) {}
	private static final int LIMIT = 4;
	private final OrderedReads<Long,List<Field>> schema = new OrderedReads<>(4000);
	private final OrderedReads<Batch,String> batch = new OrderedReads<>(4000);
	private final Semaphore permits = new Semaphore(LIMIT,true);
	private final LongAdder timedOut = new LongAdder();
	private final LongAdder unavailable = new LongAdder();
	private final AtomicInteger peak = new AtomicInteger();

	List<Field> fields(long tenant, Supplier<List<Field>> read) {
		return schema.read(tenant,() -> List.copyOf(read.get()));
	}

	String complete(long tenant, LocalDate end, Supplier<String> read) {
		return batch.read(new Batch(tenant,end),read);
	}

	<T> T query(Supplier<T> action) {
		QueryControl.checkpoint();
		try {
			if (!permits.tryAcquire(8,TimeUnit.SECONDS)) {
				timedOut.increment();
				throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
		try {
			QueryControl.checkpoint();
			peak.accumulateAndGet(LIMIT - permits.availablePermits(),Math::max);
			return action.get();
		} finally {
			permits.release();
		}
	}

	void recordFailure() {
		unavailable.increment();
	}

	Stats stats() {
		return new Stats(schema.stats(),batch.stats(),LIMIT,LIMIT - permits.availablePermits(),peak.get(),
			permits.getQueueLength(),timedOut.sum(),unavailable.sum());
	}
}
