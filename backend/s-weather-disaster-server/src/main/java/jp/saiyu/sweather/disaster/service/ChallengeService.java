package jp.saiyu.sweather.disaster.service;

import jp.saiyu.sweather.disaster.api.DeviceApiModels.ChallengeRequest;
import jp.saiyu.sweather.disaster.api.DeviceApiModels.ChallengeResponse;
import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import jp.saiyu.sweather.disaster.persistence.DbTime;

@Service
public final class ChallengeService {
    private final JdbcClient jdbc;
    private final SecureRandom random;
    private final Clock clock;
    private final SWeatherProperties properties;

    public ChallengeService(JdbcClient jdbc, SecureRandom random, Clock clock, SWeatherProperties properties) {
        this.jdbc = jdbc;
        this.random = random;
        this.clock = clock;
        this.properties = properties;
    }

    public ChallengeResponse issue(ChallengeRequest request) {
        if (!properties.security().expectedEnvironment().equals(request.environment())) {
            // Keep the outward shape identical while making the nonce unusable for the configured environment.
            request = new ChallengeRequest(request.purpose(), properties.security().expectedEnvironment(),
                    request.installationID(), request.requestID());
        }
        byte[] nonce = new byte[32];
        random.nextBytes(nonce);
        UUID challengeId = UUID.randomUUID();
        Instant now = clock.instant();
        Instant expiresAt = now.plus(Duration.ofMinutes(5));
        jdbc.sql("""
                INSERT INTO disaster_challenge(challenge_id,purpose,environment,device_id,request_id,
                  nonce_hash,expires_at,created_at)
                VALUES(:id,:purpose,:environment,:device,:requestId,:hash,:expires,:now)
                """).param("id", challengeId).param("purpose", request.purpose())
                .param("environment", request.environment())
                .param("device", request.installationID(), java.sql.Types.OTHER)
                .param("requestId", request.requestID()).param("hash", CryptoSupport.sha256(nonce))
                .param("expires", DbTime.utc(expiresAt)).param("now", DbTime.utc(now)).update();
        return new ChallengeResponse(challengeId, CryptoSupport.base64Url(nonce), expiresAt);
    }
}
