package jp.saiyu.sweather.disaster.cursor;

import static org.assertj.core.api.Assertions.*;
import jp.saiyu.sweather.disaster.api.ApiException;
import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import jp.saiyu.sweather.disaster.crypto.SecretMaterial;
import java.time.*;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class CursorCodecTest {
    @Test
    void roundTripsAndRejectsTamperingOrWrongInstallation() {
        Instant now = Instant.parse("2026-08-16T00:00:00Z");
        CursorCodec codec = new CursorCodec(new ObjectMapper(), secrets(), Clock.fixed(now, ZoneOffset.UTC));
        UUID installation = UUID.fromString("11111111-1111-1111-1111-111111111111");
        String token = codec.issue("development", installation, 7, 42);
        assertThat(codec.verify(token, "development", installation).scanThroughSequence()).isEqualTo(42);
        assertThatThrownBy(() -> codec.verify(token + "x", "development", installation)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> codec.verify(token, "development", UUID.randomUUID())).isInstanceOf(ApiException.class);
    }

    private SecretMaterial secrets() {
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        var security = new SWeatherProperties.Security(key, key, key, key, "jp.saiyu.sweather", "development", "x".repeat(32));
        var policy = new SWeatherProperties.ProductPolicy("v1", List.of("v1"), "3.1.0");
        var collector = new SWeatherProperties.Collector(false, Duration.ofSeconds(60), Duration.ofSeconds(5),
                Duration.ofSeconds(15), 1024, 1024, Duration.ofHours(6), 25);
        var apns = new SWeatherProperties.Apns(false, "", "", "jp.saiyu.sweather", "", "sandbox", 1, Duration.ofSeconds(5));
        return new SecretMaterial(new SWeatherProperties(security, policy, collector, apns));
    }
}
