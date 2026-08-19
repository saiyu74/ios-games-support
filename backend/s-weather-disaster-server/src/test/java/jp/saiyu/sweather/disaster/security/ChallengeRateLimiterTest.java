package jp.saiyu.sweather.disaster.security;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import jp.saiyu.sweather.disaster.api.ApiException;
import org.junit.jupiter.api.Test;

class ChallengeRateLimiterTest {
    @Test
    void statusHasAnIndependentSourceLimit() {
        ChallengeRateLimiter limiter = new ChallengeRateLimiter(
                Clock.fixed(Instant.parse("2026-08-19T00:00:00Z"), ZoneOffset.UTC));
        for (int index = 0; index < 120; index++) limiter.acquireStatus("203.0.113.1");

        assertThatThrownBy(() -> limiter.acquireStatus("203.0.113.1"))
                .isInstanceOf(ApiException.class);
        limiter.acquireStatus("203.0.113.2");
    }
}
