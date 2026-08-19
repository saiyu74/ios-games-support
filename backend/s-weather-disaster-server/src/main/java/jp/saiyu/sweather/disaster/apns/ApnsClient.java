package jp.saiyu.sweather.disaster.apns;

import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Qualifier;

@Component
public final class ApnsClient {
    private static final Pattern REASON = Pattern.compile("\\\"reason\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"");
    private static final Pattern TIMESTAMP = Pattern.compile("\\\"timestamp\\\"\\s*:\\s*(\\d+)");
    private final HttpClient http;
    private final ApnsJwtProvider jwt;
    private final SWeatherProperties properties;

    public ApnsClient(@Qualifier("apnsHttpClient") HttpClient externalHttpClient,
                      ApnsJwtProvider jwt, SWeatherProperties properties) {
        this.http = externalHttpClient;
        this.jwt = jwt;
        this.properties = properties;
    }

    public PreparedRequest prepare(String deviceToken, String payload, UUID apnsId, String collapseId,
                                   long expirationEpochSeconds) {
        ApnsJwtProvider.ProviderToken providerToken = jwt.token();
        String host = "production".equalsIgnoreCase(properties.apns().environment())
                ? "https://api.push.apple.com" : "https://api.sandbox.push.apple.com";
        HttpRequest request = HttpRequest.newBuilder(URI.create(host + "/3/device/" + validateToken(deviceToken)))
                .timeout(properties.apns().requestTimeout())
                .header("authorization", "bearer " + providerToken.value())
                .header("apns-topic", properties.apns().bundleId())
                .header("apns-push-type", "alert")
                .header("apns-priority", "10")
                .header("apns-expiration", Long.toString(expirationEpochSeconds))
                .header("apns-id", apnsId.toString())
                .header("apns-collapse-id", validateCollapseId(collapseId))
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8)).build();
        return new PreparedRequest(request, providerToken.generation(), apnsId);
    }

    public Result send(PreparedRequest prepared) throws Exception {
        Instant requestTime = jwt.checkedInstant();
        HttpResponse<String> response = http.send(prepared.request(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        Matcher matcher = REASON.matcher(response.body());
        Matcher timestamp = TIMESTAMP.matcher(response.body());
        return new Result(response.statusCode(), matcher.find() ? matcher.group(1) : null,
                timestamp.find() ? Long.parseLong(timestamp.group(1)) : null,
                retryAfterSeconds(response.headers().firstValue("Retry-After").orElse(null), requestTime),
                responseApnsId(response.headers().firstValue("apns-id").orElse(null)));
    }

    public ApnsJwtProvider.RefreshDecision invalidateProviderToken(PreparedRequest prepared) {
        return jwt.invalidateIfCurrent(prepared.providerTokenGeneration());
    }

    public boolean isProviderClockHealthy() {
        return jwt.isClockHealthy();
    }

    public java.time.Instant checkedInstant() {
        return jwt.checkedInstant();
    }

    public ApnsJwtProvider.AuditTime auditTime() {
        return jwt.auditTime();
    }

    private Long retryAfterSeconds(String value, Instant requestTime) {
        if (value == null || value.isBlank()) return null;
        try { return Math.max(0, Long.parseLong(value.trim())); }
        catch (NumberFormatException ignored) {
            try {
                Duration delay = Duration.between(requestTime,
                        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return Math.max(0, delay.toSeconds());
            } catch (RuntimeException invalidDate) { return null; }
        }
    }

    private String validateToken(String token) {
        String normalized = token.toLowerCase(Locale.ROOT);
        if (!normalized.matches("[0-9a-f]{64,200}")) throw new IllegalArgumentException("Invalid APNs token");
        return normalized;
    }

    private String validateCollapseId(String value) {
        if (value == null || value.isBlank() || value.getBytes(StandardCharsets.US_ASCII).length > 64
                || !value.matches("[\\x20-\\x7E]+")) {
            throw new IllegalArgumentException("Invalid APNs collapse ID");
        }
        return value;
    }

    private UUID responseApnsId(String value) {
        if (value == null) return null;
        try { return UUID.fromString(value); }
        catch (IllegalArgumentException invalid) { return null; }
    }

    public record PreparedRequest(HttpRequest request, long providerTokenGeneration, UUID apnsId) {
        public PreparedRequest(HttpRequest request, long providerTokenGeneration) {
            this(request, providerTokenGeneration, null);
        }
    }
    public record Result(int status, String reason, Long timestampMillis, Long retryAfterSeconds,
                         UUID responseApnsId) {
        public Result(int status, String reason, Long timestampMillis, Long retryAfterSeconds) {
            this(status, reason, timestampMillis, retryAfterSeconds, null);
        }
    }
}
