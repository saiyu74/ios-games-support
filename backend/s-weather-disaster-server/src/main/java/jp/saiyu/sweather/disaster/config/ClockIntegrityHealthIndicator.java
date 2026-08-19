package jp.saiyu.sweather.disaster.config;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

@Component("clockIntegrity")
public final class ClockIntegrityHealthIndicator implements HealthIndicator {
    private final ClockIntegrityGuard clockIntegrity;

    public ClockIntegrityHealthIndicator(ClockIntegrityGuard clockIntegrity) {
        this.clockIntegrity = clockIntegrity;
    }

    @Override
    public Health health() {
        return clockIntegrity.isHealthy()
                ? Health.up().build()
                : Health.down().withDetail("reason", "clock_integrity_failure").build();
    }
}
