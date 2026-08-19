package jp.saiyu.sweather.disaster.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ClockIntegrityGuardTest {
    private static final Instant START = Instant.parse("2026-08-19T00:00:00Z");

    @Test
    void returnsTheSameValidatedWallTimeUsedForDownstreamWork() {
        MutableClock wall = new MutableClock(START);
        AtomicLong monotonic = new AtomicLong();
        ClockIntegrityGuard guard = new ClockIntegrityGuard(wall, monotonic::get);
        wall.advance(Duration.ofSeconds(10));
        monotonic.addAndGet(Duration.ofSeconds(10).toNanos());

        assertThat(guard.checkedInstant()).isEqualTo(START.plusSeconds(10));
        assertThat(guard.isHealthy()).isTrue();
    }

    @Test
    void clockJumpPermanentlyClosesAllTimeDependentProcessingAndReadiness() {
        MutableClock wall = new MutableClock(START);
        AtomicLong monotonic = new AtomicLong();
        ClockIntegrityGuard guard = new ClockIntegrityGuard(wall, monotonic::get);
        wall.advance(Duration.ofMinutes(2));
        monotonic.addAndGet(Duration.ofSeconds(1).toNanos());

        assertThatThrownBy(guard::checkedInstant)
                .isInstanceOf(ClockIntegrityGuard.ClockIntegrityException.class);
        assertThat(guard.isHealthy()).isFalse();
        assertThat(new ClockIntegrityHealthIndicator(guard).health().getStatus().getCode()).isEqualTo("DOWN");
        assertThatThrownBy(guard::checkedInstant)
                .isInstanceOf(ClockIntegrityGuard.ClockIntegrityException.class)
                .hasMessageContaining("integrity check has failed");
    }

    @Test
    void auditAfterWallClockJumpUsesMonotonicTimeWithoutRestoringHealth() {
        MutableClock wall = new MutableClock(START);
        AtomicLong monotonic = new AtomicLong();
        ClockIntegrityGuard guard = new ClockIntegrityGuard(wall, monotonic::get);
        wall.advance(Duration.ofMinutes(2));
        monotonic.addAndGet(Duration.ofSeconds(1).toNanos());

        assertThatThrownBy(guard::checkedInstant)
                .isInstanceOf(ClockIntegrityGuard.ClockIntegrityException.class);
        monotonic.addAndGet(Duration.ofSeconds(2).toNanos());

        assertThat(guard.trustedAuditInstant()).isEqualTo(START.plusSeconds(3));
        assertThat(guard.isHealthy()).isFalse();
        assertThatThrownBy(guard::checkedInstant)
                .isInstanceOf(ClockIntegrityGuard.ClockIntegrityException.class);
    }

    private static final class MutableClock extends Clock {
        private Instant instant;
        private MutableClock(Instant instant) { this.instant = instant; }
        private void advance(Duration duration) { instant = instant.plus(duration); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
