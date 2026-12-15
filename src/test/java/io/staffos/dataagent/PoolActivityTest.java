package io.staffos.dataagent;

import java.sql.SQLTimeoutException;
import java.time.Instant;
import java.util.concurrent.CancellationException;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import io.staffos.dataagent.PoolActivity.Outcome;

class PoolActivityTest {
	private final PoolActivity activity = new PoolActivity();
	private final Instant now = Instant.parse("2026-12-15T07:00:00Z");

	@Test
	void separatesAdmissionAcquisitionAndHoldDurations() {
		for (int i=1;i<=20;i++) activity.add(now.plusSeconds(i),Outcome.COMPLETE,i*1000000L,i*2000000L);
		var summary = activity.snapshot(now.plusSeconds(30));
		assertThat(summary.waitP95()).isEqualTo(19);
		assertThat(summary.heldP95()).isEqualTo(38);
		activity.add(now.plusSeconds(31),Outcome.SATURATED,0,null);
		activity.add(now.plusSeconds(32),Outcome.ACQUIRE_FAILED,5000000000L,null);
		var failed = activity.snapshot(now.plusSeconds(34));
		assertThat(failed.samples()).isEqualTo(22);
		assertThat(failed.saturated()).isEqualTo(1);
		assertThat(failed.failures()).isEqualTo(1);
		assertThat(failed.borrowed()).isEqualTo(20);
		assertThat(failed.recent()).hasSize(8);
		assertThat(failed.recent().get(0).heldMillis()).isNull();
		assertThat(failed.heldP95()).isEqualTo(38);
		assertThat(failed.waitP95()).isEqualTo(20);
	}

	@Test
	void samplesExpireAndCoverBoundedWindow() {
		for (int i=0;i<500;i++) activity.add(now.plusSeconds(i),Outcome.COMPLETE,0,0L);
		assertThat(activity.snapshot(now.plusSeconds(500)).samples()).isEqualTo(256);
		assertThat(activity.snapshot(now.plusSeconds(1399)).samples()).isEqualTo(1);
		assertThat(activity.snapshot(now.plusSeconds(1400)).samples()).isZero();
	}

	@Test
	void detectsWrappedTimeoutsAndDoesNotTreatPolicyChecksAsSourceFailure() {
		assertThat(PoolActivity.outcome(new IllegalStateException(new SQLTimeoutException()))).isEqualTo(Outcome.TIMEOUT);
		assertThat(PoolActivity.outcome(new CancellationException())).isEqualTo(Outcome.CANCELLED);
		assertThat(PoolActivity.outcome(SalesScope.denied())).isEqualTo(Outcome.REJECTED);
		assertThat(PoolActivity.outcome(new IllegalStateException())).isEqualTo(Outcome.FAILED);
	}
}
