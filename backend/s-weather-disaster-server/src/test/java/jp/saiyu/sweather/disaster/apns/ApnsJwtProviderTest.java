package jp.saiyu.sweather.disaster.apns;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;
import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import jp.saiyu.sweather.disaster.config.ClockIntegrityGuard;
import org.junit.jupiter.api.Test;

class ApnsJwtProviderTest {
    private static final Instant START = Instant.parse("2026-08-19T00:00:00Z");

    @Test
    void matchingWallAndMonotonicProgressRemainsHealthy() {
        MutableClock wall = new MutableClock(START);
        AtomicLong monotonic = new AtomicLong();
        ApnsJwtProvider provider = new ApnsJwtProvider(mock(SWeatherProperties.class), wall, monotonic::get);

        wall.advance(Duration.ofMinutes(10));
        monotonic.addAndGet(Duration.ofMinutes(10).toNanos());

        assertThat(provider.isClockHealthy()).isTrue();
    }

    @Test
    void forwardWallClockJumpPermanentlyStopsProviderTokens() {
        assertClockJumpIsRejected(Duration.ofMinutes(2), Duration.ofSeconds(1));
    }

    @Test
    void backwardWallClockJumpPermanentlyStopsProviderTokens() {
        assertClockJumpIsRejected(Duration.ofMinutes(-2), Duration.ofSeconds(1));
    }

    @Test
    void auditTimeAfterWallClockJumpUsesMonotonicProgressAndKeepsProviderStopped() {
        MutableClock wall = new MutableClock(START);
        AtomicLong monotonic = new AtomicLong();
        ApnsJwtProvider provider = new ApnsJwtProvider(mock(SWeatherProperties.class), wall, monotonic::get);
        wall.advance(Duration.ofMinutes(2));
        monotonic.addAndGet(Duration.ofSeconds(1).toNanos());

        assertThat(provider.isClockHealthy()).isFalse();
        monotonic.addAndGet(Duration.ofSeconds(2).toNanos());

        assertThat(provider.auditTime()).isEqualTo(new ApnsJwtProvider.AuditTime(START.plusSeconds(3), false));
        assertThat(provider.isClockHealthy()).isFalse();
        assertThatThrownBy(provider::checkedInstant)
                .isInstanceOf(ClockIntegrityGuard.ClockIntegrityException.class);
    }

    private void assertClockJumpIsRejected(Duration wallAdvance, Duration monotonicAdvance) {
        MutableClock wall = new MutableClock(START);
        AtomicLong monotonic = new AtomicLong();
        ApnsJwtProvider provider = new ApnsJwtProvider(mock(SWeatherProperties.class), wall, monotonic::get);
        wall.advance(wallAdvance);
        monotonic.addAndGet(monotonicAdvance.toNanos());

        assertThat(provider.isClockHealthy()).isFalse();
        assertThatThrownBy(provider::token)
                .isInstanceOf(ClockIntegrityGuard.ClockIntegrityException.class)
                .hasMessageContaining("clock integrity check has failed");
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
