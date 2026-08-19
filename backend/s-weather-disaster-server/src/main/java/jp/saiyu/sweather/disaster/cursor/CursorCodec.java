package jp.saiyu.sweather.disaster.cursor;

import tools.jackson.databind.ObjectMapper;
import jp.saiyu.sweather.disaster.api.ApiException;
import jp.saiyu.sweather.disaster.api.RecoveryAction;
import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import jp.saiyu.sweather.disaster.crypto.SecretMaterial;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public final class CursorCodec {
    private static final String PREFIX = "v1.";
    private static final Duration VALIDITY = Duration.ofDays(35);
    private final ObjectMapper objectMapper;
    private final byte[] key;
    private final Clock clock;

    public CursorCodec(ObjectMapper objectMapper, SecretMaterial secrets, Clock clock) {
        this.objectMapper = objectMapper;
        this.key = secrets.cursorKey();
        this.clock = clock;
    }

    public String issue(String environment, UUID installationId, long subscriptionRevision, long scanThroughSequence) {
        Instant issuedAt = clock.instant();
        CursorPayload payload = new CursorPayload(environment,
                CryptoSupport.base64Url(CryptoSupport.hmacSha256(key, installationId.toString().getBytes(StandardCharsets.UTF_8))),
                subscriptionRevision, scanThroughSequence, issuedAt, issuedAt.plus(VALIDITY));
        try {
            byte[] bytes = objectMapper.writeValueAsBytes(payload);
            byte[] signature = CryptoSupport.hmacSha256(key, bytes);
            return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
                    + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
        } catch (Exception e) {
            throw new IllegalStateException("Could not encode cursor", e);
        }
    }

    public CursorPayload verify(String token, String environment, UUID installationId) {
        try {
            if (token == null || !token.startsWith(PREFIX)) throw new IllegalArgumentException();
            String[] parts = token.substring(PREFIX.length()).split("\\.", -1);
            if (parts.length != 2) throw new IllegalArgumentException();
            byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[0]);
            byte[] signature = Base64.getUrlDecoder().decode(parts[1]);
            if (!CryptoSupport.constantTimeEquals(signature, CryptoSupport.hmacSha256(key, payloadBytes))) {
                throw new IllegalArgumentException();
            }
            CursorPayload payload = objectMapper.readValue(payloadBytes, CursorPayload.class);
            String expectedBinding = CryptoSupport.base64Url(CryptoSupport.hmacSha256(key,
                    installationId.toString().getBytes(StandardCharsets.UTF_8)));
            if (!environment.equals(payload.environment()) || !expectedBinding.equals(payload.installationBinding())) {
                throw new IllegalArgumentException();
            }
            return payload;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.of(HttpStatus.BAD_REQUEST, "cursor_invalid", RecoveryAction.fetchInstallation,
                    "Cursor is invalid");
        }
    }

    public boolean expired(CursorPayload payload) {
        return !clock.instant().isBefore(payload.expiresAt());
    }

    public ApiException expiredProblem(String resetCursor, long revision, boolean truncated, Instant oldest) {
        var details = new java.util.LinkedHashMap<String, Object>();
        details.put("resetCursor", resetCursor);
        details.put("currentSubscriptionRevision", revision);
        details.put("historyTruncated", truncated);
        if (truncated) details.put("oldestAvailableAt", oldest);
        return new ApiException(HttpStatus.GONE, "cursor_expired", "Cursor has expired", false,
                RecoveryAction.replaceCursor, null, details);
    }

    public ApiException subscriptionChanged(String resetCursor, long revision) {
        return new ApiException(HttpStatus.CONFLICT, "cursor_subscription_changed",
                "Subscription changed", false, RecoveryAction.replaceCursor, null,
                Map.of("resetCursor", resetCursor, "currentSubscriptionRevision", revision,
                        "historyTruncated", false));
    }

    public record CursorPayload(String environment, String installationBinding,
                                long subscriptionRevision, long scanThroughSequence,
                                Instant issuedAt, Instant expiresAt) {}
}
