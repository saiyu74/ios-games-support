package jp.saiyu.sweather.disaster.config;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Permanently closes time-dependent processing after a material wall-clock discontinuity. */
@Component
public final class ClockIntegrityGuard {
    private static final Duration MAX_DEVIATION = Duration.ofSeconds(30);
    private final Clock clock;
    private final LongSupplier monotonicNanos;
    private Instant lastWallTime;
    private long lastMonotonicNanos;
    private boolean healthy = true;

    @Autowired
    public ClockIntegrityGuard(Clock clock) {
        this(clock, System::nanoTime);
    }

    public ClockIntegrityGuard(Clock clock, LongSupplier monotonicNanos) {
        this.clock = clock;
        this.monotonicNanos = monotonicNanos;
        this.lastWallTime = clock.instant();
        this.lastMonotonicNanos = monotonicNanos.getAsLong();
    }

    public synchronized Instant checkedInstant() {
        if (!healthy) throw new ClockIntegrityException("server clock integrity check has failed");
        Instant now = clock.instant();
        long monotonicNow = monotonicNanos.getAsLong();
        long elapsedNanos = monotonicNow - lastMonotonicNanos;
        if (elapsedNanos < 0) halt();
        Instant expected = lastWallTime.plusNanos(elapsedNanos);
        if (Duration.between(expected, now).abs().compareTo(MAX_DEVIATION) > 0) halt();
        lastWallTime = now;
        lastMonotonicNanos = monotonicNow;
        return now;
    }

    public synchronized boolean isHealthy() {
        if (!healthy) return false;
        try {
            checkedInstant();
            return true;
        } catch (ClockIntegrityException invalidClock) {
            return false;
        }
    }

    /**
     * Returns a monotonic-derived timestamp for completing audit of work that already crossed an external boundary.
     * This never restores health and must not be used to authorize new work.
     */
    public synchronized Instant trustedAuditInstant() {
        long monotonicNow = monotonicNanos.getAsLong();
        long elapsedNanos = monotonicNow - lastMonotonicNanos;
        if (elapsedNanos < 0) {
            healthy = false;
            throw new ClockIntegrityException("monotonic clock moved backwards");
        }
        return lastWallTime.plusNanos(elapsedNanos);
    }

    private void halt() {
        healthy = false;
        throw new ClockIntegrityException("server clock changed by more than "
                + MAX_DEVIATION.toSeconds() + " seconds");
    }

    public static final class ClockIntegrityException extends IllegalStateException {
        public ClockIntegrityException(String message) { super(message); }
    }
}
