package jp.saiyu.sweather.disaster.security;

import jp.saiyu.sweather.disaster.api.ApiException;
import jp.saiyu.sweather.disaster.api.RecoveryAction;
import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public final class ChallengeRateLimiter {
    private static final long WINDOW_SECONDS = 60;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();
    private final Clock clock;

    public ChallengeRateLimiter(Clock clock) { this.clock = clock; }

    public void acquire(String source, UUID installationId) {
        long window = clock.instant().getEpochSecond() / WINDOW_SECONDS;
        check("source:" + CryptoSupport.sha256Base64Url(source), window, 30);
        if (installationId != null) check("installation:" + installationId, window, 10);
        if (windows.size() > 10_000) windows.entrySet().removeIf(entry -> entry.getValue().window() < window - 1);
    }

    public void acquireStatus(String source) {
        long window = clock.instant().getEpochSecond() / WINDOW_SECONDS;
        check("status-source:" + CryptoSupport.sha256Base64Url(source), window, 120);
        prune(window);
    }

    private void prune(long window) {
        if (windows.size() > 10_000) windows.entrySet().removeIf(entry -> entry.getValue().window() < window - 1);
    }

    private void check(String key, long window, int limit) {
        Window value = windows.compute(key, (ignored, current) -> {
            if (current == null || current.window() != window) return new Window(window, 1);
            return new Window(window, current.count() + 1);
        });
        if (value.count() > limit) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "rate_limited", "Too many challenge requests",
                    true, RecoveryAction.retry, 60, java.util.Map.of());
        }
    }

    private record Window(long window, int count) {}
}
