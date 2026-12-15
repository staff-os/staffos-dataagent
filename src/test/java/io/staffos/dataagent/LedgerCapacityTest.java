package io.staffos.dataagent;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class LedgerCapacityTest {
	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(5,SECONDS)) throw new AssertionError("未及时到达检查点");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	@Test
	void checksRequestedAfterReadBeganMustWaitForANewRead() throws Exception {
		var pool = Executors.newFixedThreadPool(5);
		var reads = new OrderedReads<Long,Integer>(3000);
		var start = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var counter = new AtomicInteger();
		try {
			var first = pool.submit(() -> reads.read(1L,() -> {
				int old = counter.incrementAndGet();
				start.countDown();
				await(release);
				return old;
			}));
			await(start);
			var second = pool.submit(() -> reads.read(1L,counter::incrementAndGet));
			var third = pool.submit(() -> reads.read(1L,counter::incrementAndGet));
			for (int i=0;i<200 && reads.stats().joined()==0;i++) Thread.sleep(5);
			assertThat(reads.stats().joined()).isEqualTo(1);
			assertThat(reads.read(2L,() -> 88)).isEqualTo(88);
			release.countDown();
			assertThat(first.get(2,SECONDS)).isEqualTo(1);
			assertThat(second.get(2,SECONDS)).isEqualTo(2);
			assertThat(third.get(2,SECONDS)).isEqualTo(2);
			assertThat(reads.read(1L,counter::incrementAndGet)).isEqualTo(3);
			assertThat(reads.stats().reads()).isEqualTo(4);
		} finally {
			release.countDown();
			pool.shutdownNow();
		}
	}

	@Test
	void timedOutReadDoesNotPreventRecoveryOrBlockAnotherTenant() throws Exception {
		var pool = Executors.newSingleThreadExecutor();
		var reads = new OrderedReads<Long,Integer>(30);
		var start = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		try {
			var first = pool.submit(() -> reads.read(1L,() -> {
				start.countDown();
				await(release);
				return 1;
			}));
			await(start);
			assertThatThrownBy(() -> reads.read(1L,() -> 2)).isInstanceOfSatisfying(ResponseStatusException.class,
				e -> assertThat(e.getStatusCode().value()).isEqualTo(503));
			assertThat(reads.stats().timedOut()).isEqualTo(1);
			assertThat(reads.read(2L,() -> 3)).isEqualTo(3);
			release.countDown();
			assertThat(first.get(2,SECONDS)).isEqualTo(1);
			assertThatThrownBy(() -> reads.read(1L,() -> {throw Metadata.conflict();})).isInstanceOfSatisfying(ResponseStatusException.class,
				e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
			assertThat(reads.read(1L,() -> 4)).isEqualTo(4);
			assertThat(reads.stats().failures()).isEqualTo(1);
		} finally {
			release.countDown();
			pool.shutdownNow();
		}
	}

	@Test
	void failureAndCancellationAlwaysReturnCapacity() {
		var capacity = new LedgerCapacity();
		for (int i=0;i<10;i++) {
			assertThatThrownBy(() -> capacity.query(() -> {throw SalesScope.denied();})).isInstanceOf(ResponseStatusException.class);
			assertThat(capacity.stats().active()).isZero();
		}
		var token = new QueryControl();
		QueryControl.ACTIVE.set(token);
		try {
			token.cancel();
			assertThatThrownBy(() -> capacity.query(() -> 0)).isInstanceOf(java.util.concurrent.CancellationException.class);
		} finally {
			QueryControl.ACTIVE.remove();
		}
		assertThat(capacity.query(() -> 9)).isEqualTo(9);
		assertThat(capacity.stats().peak()).isEqualTo(1);
	}
}
