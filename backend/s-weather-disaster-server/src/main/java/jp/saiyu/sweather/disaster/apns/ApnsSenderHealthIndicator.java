package jp.saiyu.sweather.disaster.apns;

import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import jp.saiyu.sweather.disaster.config.StartupReadiness;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

@Component("apnsSender")
public final class ApnsSenderHealthIndicator implements HealthIndicator {
    private final DeliveryWorker worker;
    private final SWeatherProperties properties;
    private final StartupReadiness startupReadiness;

    public ApnsSenderHealthIndicator(DeliveryWorker worker, SWeatherProperties properties,
                                     StartupReadiness startupReadiness) {
        this.worker = worker;
        this.properties = properties;
        this.startupReadiness = startupReadiness;
    }

    @Override
    public Health health() {
        if (!startupReadiness.isReady()) {
            return Health.down().withDetail("reason", "startup_validation_pending").build();
        }
        if (!properties.apns().enabled()) return Health.up().withDetail("enabled", false).build();
        if (worker.isClockHalted()) {
            return Health.down().withDetail("reason", "clock_integrity_failure")
                    .withDetail("enabled", true).withDetail("halted", true)
                    .withDetail("workerCount", properties.apns().workerCount())
                    .withDetail("requestTimeout", properties.apns().requestTimeout().toString()).build();
        }
        boolean halted = worker.isHalted();
        Health.Builder health = halted
                ? Health.down().withDetail("reason", "permanent_apns_provider_error")
                : Health.up();
        return health.withDetail("enabled", true)
                .withDetail("halted", halted)
                .withDetail("workerCount", properties.apns().workerCount())
                .withDetail("requestTimeout", properties.apns().requestTimeout().toString())
                .build();
    }
}
