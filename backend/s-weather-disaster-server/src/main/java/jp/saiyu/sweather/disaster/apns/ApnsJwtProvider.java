package jp.saiyu.sweather.disaster.apns;

import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import jp.saiyu.sweather.disaster.config.ClockIntegrityGuard;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.AlgorithmParameters;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public final class ApnsJwtProvider {
    private static final long MAX_AGE_SECONDS = 50 * 60;
    private static final long MIN_REFRESH_INTERVAL_SECONDS = 20 * 60;
    private final SWeatherProperties properties;
    private final ClockIntegrityGuard clockIntegrity;
    private volatile Cached cached;
    private volatile PrivateKey privateKey;
    private long nextGeneration;

    @Autowired
    public ApnsJwtProvider(SWeatherProperties properties, ClockIntegrityGuard clockIntegrity) {
        this.properties = properties;
        this.clockIntegrity = clockIntegrity;
    }

    public ApnsJwtProvider(SWeatherProperties properties, Clock clock) {
        this(properties, new ClockIntegrityGuard(clock));
    }

    ApnsJwtProvider(SWeatherProperties properties, Clock clock, LongSupplier monotonicNanos) {
        this(properties, new ClockIntegrityGuard(clock, monotonicNanos));
    }

    public synchronized ProviderToken token() {
        Instant now = observeClock();
        if (cached != null && now.isBefore(cached.issuedAt().plusSeconds(MAX_AGE_SECONDS))) {
            return new ProviderToken(cached.value(), cached.generation());
        }
        requireConfigured();
        try {
            String header = b64(("{\"alg\":\"ES256\",\"kid\":\"" + json(properties.apns().keyId()) + "\"}")
                    .getBytes(StandardCharsets.UTF_8));
            String claims = b64(("{\"iss\":\"" + json(properties.apns().teamId()) + "\",\"iat\":"
                    + now.getEpochSecond() + "}").getBytes(StandardCharsets.UTF_8));
            byte[] signingInput = (header + "." + claims).getBytes(StandardCharsets.US_ASCII);
            Signature signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(loadKey());
            signer.update(signingInput);
            String value = header + "." + claims + "." + b64(derToJose(signer.sign(), 64));
            cached = new Cached(value, now, ++nextGeneration);
            return new ProviderToken(value, cached.generation());
        } catch (Exception e) {
            throw new IllegalStateException("Could not create APNs provider token", e);
        }
    }

    public synchronized RefreshDecision invalidateIfCurrent(long generation) {
        Instant now = observeClock();
        if (cached == null || cached.generation() != generation) return new RefreshDecision(true, 0);
        long retryAfter = Duration.between(now,
                cached.issuedAt().plusSeconds(MIN_REFRESH_INTERVAL_SECONDS)).toSeconds();
        if (retryAfter > 0) return new RefreshDecision(false, Math.max(1, retryAfter));
        cached = null;
        return new RefreshDecision(true, 0);
    }

    public synchronized void validatePrivateKey(byte[] pemBytes) {
        requireConfigured();
        try {
            ECPrivateKey key = (ECPrivateKey) parseKey(pemBytes);
            AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec("secp256r1"));
            ECParameterSpec expected = parameters.getParameterSpec(ECParameterSpec.class);
            ECParameterSpec actual = key.getParams();
            if (actual == null || !sameCurve(actual, expected)) {
                throw new IllegalArgumentException("APNs private key must use the P-256 curve");
            }
            privateKey = key;
        } catch (Exception e) {
            privateKey = null;
            throw new IllegalStateException("APNs private key must be a readable PKCS#8 P-256 EC key", e);
        }
    }

    private PrivateKey loadKey() {
        if (privateKey == null) {
            throw new IllegalStateException("APNs private key has not passed startup validation");
        }
        return privateKey;
    }

    public synchronized boolean isClockHealthy() {
        boolean healthy = clockIntegrity.isHealthy();
        if (!healthy) cached = null;
        return healthy;
    }

    public synchronized Instant checkedInstant() {
        return observeClock();
    }

    public synchronized AuditTime auditTime() {
        try {
            return new AuditTime(observeClock(), true);
        } catch (ClockIntegrityGuard.ClockIntegrityException invalidClock) {
            return new AuditTime(clockIntegrity.trustedAuditInstant(), false);
        }
    }

    private Instant observeClock() {
        try {
            return clockIntegrity.checkedInstant();
        } catch (ClockIntegrityGuard.ClockIntegrityException invalidClock) {
            cached = null;
            throw invalidClock;
        }
    }

    private PrivateKey parseKey(byte[] pemBytes) throws Exception {
        String pem = new String(pemBytes, StandardCharsets.US_ASCII);
        String encoded = pem.replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", "");
        return KeyFactory.getInstance("EC").generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(encoded)));
    }

    private boolean sameCurve(ECParameterSpec actual, ECParameterSpec expected) {
        return actual.getCurve().equals(expected.getCurve())
                && actual.getGenerator().equals(expected.getGenerator())
                && actual.getOrder().equals(expected.getOrder())
                && actual.getCofactor() == expected.getCofactor();
    }

    private void requireConfigured() {
        if (blank(properties.apns().teamId()) || blank(properties.apns().keyId())
                || blank(properties.apns().privateKeyPath())) {
            throw new IllegalStateException("APNs credentials are not configured");
        }
    }

    static byte[] derToJose(byte[] der, int outputLength) {
        if (der.length < 8 || der[0] != 0x30) throw new IllegalArgumentException("Invalid ECDSA signature");
        int offset = der[1] == (byte) 0x81 ? 3 : 2;
        if (der[offset++] != 0x02) throw new IllegalArgumentException("Invalid ECDSA signature");
        int rLength = der[offset++] & 0xff;
        byte[] r = Arrays.copyOfRange(der, offset, offset + rLength);
        offset += rLength;
        if (der[offset++] != 0x02) throw new IllegalArgumentException("Invalid ECDSA signature");
        int sLength = der[offset++] & 0xff;
        byte[] s = Arrays.copyOfRange(der, offset, offset + sLength);
        byte[] jose = new byte[outputLength];
        copyUnsigned(r, jose, 0, outputLength / 2);
        copyUnsigned(s, jose, outputLength / 2, outputLength / 2);
        return jose;
    }

    private static void copyUnsigned(byte[] source, byte[] target, int targetOffset, int width) {
        int sourceOffset = source.length > width ? source.length - width : 0;
        int count = Math.min(source.length, width);
        System.arraycopy(source, sourceOffset, target, targetOffset + width - count, count);
    }

    private String b64(byte[] value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(value); }
    private String json(String value) { return value.replace("\\", "\\\\").replace("\"", "\\\""); }
    private boolean blank(String value) { return value == null || value.isBlank(); }
    public record ProviderToken(String value, long generation) {}
    public record AuditTime(Instant instant, boolean clockHealthy) {}
    public record RefreshDecision(boolean refreshAvailable, long retryAfterSeconds) {}
    private record Cached(String value, Instant issuedAt, long generation) {}
}
