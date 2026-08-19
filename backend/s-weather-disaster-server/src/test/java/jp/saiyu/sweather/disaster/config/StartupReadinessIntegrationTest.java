package jp.saiyu.sweather.disaster.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

class StartupReadinessIntegrationTest {
    private static final CountDownLatch[] scheduledAttempt = new CountDownLatch[1];
    private static final CountDownLatch[] permittedAttempt = new CountDownLatch[1];
    private static final AtomicInteger permittedExecutions = new AtomicInteger();
    private static volatile StartupReadiness readiness;

    @BeforeEach
    void resetProbe() {
        scheduledAttempt[0] = new CountDownLatch(1);
        permittedAttempt[0] = new CountDownLatch(1);
        permittedExecutions.set(0);
        readiness = null;
    }

    @Test
    void failingApplicationRunnerNeverOpensScheduledProcessing() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(FailingRunnerConfiguration.class)
                .web(WebApplicationType.NONE)
                .properties("spring.main.banner-mode=off", "logging.level.root=OFF")
                .run())
                .hasStackTraceContaining("deliberate startup failure");

        assertThat(readiness).isNotNull();
        assertThat(readiness.isReady()).isFalse();
        assertThat(permittedExecutions).hasValue(0);
    }

    @Test
    void successfulApplicationStartupOpensScheduledProcessingAfterReadyEvent() throws Exception {
        try (var context = new SpringApplicationBuilder(SuccessfulRunnerConfiguration.class)
                .web(WebApplicationType.NONE)
                .properties("spring.main.banner-mode=off", "logging.level.root=OFF")
                .run()) {
            assertThat(readiness).isNotNull();
            assertThat(readiness.isReady()).isTrue();
            assertThat(permittedAttempt[0].await(Duration.ofSeconds(5).toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            assertThat(permittedExecutions.get()).isPositive();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class FailingRunnerConfiguration {
        @Bean
        StartupReadiness startupReadiness() {
            readiness = new StartupReadiness();
            return readiness;
        }

        @Bean
        ScheduledProbe scheduledProbe(StartupReadiness startupReadiness) {
            return new ScheduledProbe(startupReadiness);
        }

        @Bean
        ApplicationRunner deliberateFailure() {
            return arguments -> {
                if (!scheduledAttempt[0].await(Duration.ofSeconds(5).toMillis(), TimeUnit.MILLISECONDS)) {
                    throw new IllegalStateException("scheduled probe did not run before startup failure");
                }
                throw new IllegalStateException("deliberate startup failure");
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    static class SuccessfulRunnerConfiguration {
        @Bean
        StartupReadiness startupReadiness() {
            readiness = new StartupReadiness();
            return readiness;
        }

        @Bean
        ScheduledProbe scheduledProbe(StartupReadiness startupReadiness) {
            return new ScheduledProbe(startupReadiness);
        }

        @Bean
        ApplicationRunner successfulRunner() {
            return arguments -> {
                if (!scheduledAttempt[0].await(Duration.ofSeconds(5).toMillis(), TimeUnit.MILLISECONDS)) {
                    throw new IllegalStateException("scheduled probe did not run before startup success");
                }
            };
        }
    }

    static final class ScheduledProbe {
        private final StartupReadiness startupReadiness;

        ScheduledProbe(StartupReadiness startupReadiness) {
            this.startupReadiness = startupReadiness;
        }

        @Scheduled(fixedDelay = 1)
        public void tick() {
            scheduledAttempt[0].countDown();
            if (startupReadiness.isReady()) {
                permittedExecutions.incrementAndGet();
                permittedAttempt[0].countDown();
            }
        }
    }
}
