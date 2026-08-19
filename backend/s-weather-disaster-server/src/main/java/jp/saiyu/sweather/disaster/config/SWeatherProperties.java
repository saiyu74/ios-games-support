package jp.saiyu.sweather.disaster.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("sweather")
public record SWeatherProperties(
        Security security,
        ProductPolicy productPolicy,
        Collector collector,
        Apns apns) {

    public record Security(
            String tokenEncryptionKeyBase64,
            String tokenHashKeyBase64,
            String idempotencyKeyBase64,
            String cursorKeyBase64,
            String expectedBundleId,
            String expectedEnvironment,
            String developmentProof) {}

    public record ProductPolicy(
            String currentVersion,
            List<String> supportedVersions,
            String minimumSupportedAppVersion) {}

    public record Collector(
            boolean enabled,
            Duration fixedRate,
            Duration connectTimeout,
            Duration requestTimeout,
            int maxFeedBytes,
            int maxBulletinBytes,
            Duration auditDelay,
            int auditBatchSize) {}

    public record Apns(
            boolean enabled,
            String teamId,
            String keyId,
            String bundleId,
            String privateKeyPath,
            String environment,
            int workerCount,
            Duration requestTimeout) {}
}
