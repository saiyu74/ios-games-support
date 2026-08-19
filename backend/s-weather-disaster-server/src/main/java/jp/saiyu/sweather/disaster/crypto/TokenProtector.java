package jp.saiyu.sweather.disaster.crypto;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public final class TokenProtector {
    private final SecretMaterial secrets;
    private final SecureRandom random;

    public TokenProtector(SecretMaterial secrets, SecureRandom random) {
        this.secrets = secrets;
        this.random = random;
    }

    public ProtectedToken protect(UUID installationId, String environment, String bundleId, String token) {
        byte[] raw = token.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.US_ASCII);
        return new ProtectedToken(
                CryptoSupport.encryptAesGcm(secrets.tokenEncryptionKey(), raw,
                        aad(installationId, environment, bundleId), random),
                CryptoSupport.hmacSha256(secrets.tokenHashKey(), raw));
    }

    public String reveal(UUID installationId, String environment, String bundleId, byte[] encrypted) {
        return new String(CryptoSupport.decryptAesGcm(secrets.tokenEncryptionKey(), encrypted,
                aad(installationId, environment, bundleId)), StandardCharsets.US_ASCII);
    }

    private byte[] aad(UUID installationId, String environment, String bundleId) {
        return ("SWEATHER-APNS-TOKEN-V1\0" + installationId + "\0" + environment + "\0" + bundleId)
                .getBytes(StandardCharsets.UTF_8);
    }

    public record ProtectedToken(byte[] encrypted, byte[] hash) {}
}
