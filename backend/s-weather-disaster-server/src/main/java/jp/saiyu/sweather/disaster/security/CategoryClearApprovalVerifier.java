package jp.saiyu.sweather.disaster.security;

import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import jp.saiyu.sweather.disaster.domain.DisasterKind;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class CategoryClearApprovalVerifier {
    private final String operatorPublicKey;
    private final String approverPublicKey;
    private final Clock clock;

    public CategoryClearApprovalVerifier(
            @Value("${sweather.management.clear-operator-public-key-base64:}") String operatorPublicKey,
            @Value("${sweather.management.clear-approver-public-key-base64:}") String approverPublicKey,
            Clock clock) {
        this.operatorPublicKey = operatorPublicKey;
        this.approverPublicKey = approverPublicKey;
        this.clock = clock;
    }

    public Approval verifyOperator(String token, DisasterKind category, byte[] sourceHash) {
        return verify(token, "operator", category, sourceHash, operatorPublicKey);
    }

    public Approval verifyApprover(String token, DisasterKind category, byte[] sourceHash) {
        return verify(token, "approver", category, sourceHash, approverPublicKey);
    }

    private Approval verify(String token, String expectedRole, DisasterKind category, byte[] sourceHash,
                            String encodedPublicKey) {
        try {
            if (encodedPublicKey == null || encodedPublicKey.isBlank()) {
                throw new IllegalStateException("Category clear approval public keys are not configured");
            }
            String[] parts = token == null ? new String[0] : token.split("\\.", -1);
            if (parts.length != 2) throw new IllegalArgumentException("Invalid category clear approval token");
            byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[0]);
            byte[] signatureBytes = Base64.getUrlDecoder().decode(parts[1]);
            String canonicalToken = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadBytes) + "."
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(signatureBytes);
            if (!canonicalToken.equals(token)) {
                throw new IllegalArgumentException("Category clear approval token encoding is not canonical");
            }
            String[] fields = new String(payloadBytes, StandardCharsets.UTF_8).split("\\|", -1);
            if (fields.length != 7 || !"v1".equals(fields[0]) || !expectedRole.equals(fields[1])
                    || !category.name().equals(fields[2])) {
                throw new IllegalArgumentException("Category clear approval binding is invalid");
            }
            byte[] approvedSource = Base64.getUrlDecoder().decode(fields[3]);
            if (!CryptoSupport.constantTimeEquals(sourceHash, approvedSource)) {
                throw new IllegalArgumentException("Category clear approval is for another halt");
            }
            Instant expiresAt = Instant.ofEpochSecond(Long.parseLong(fields[4]));
            Instant issuedAt = Instant.ofEpochSecond(Long.parseLong(fields[5]));
            Instant now = clock.instant();
            if (!expiresAt.isAfter(issuedAt) || !now.isBefore(expiresAt) || issuedAt.isAfter(now.plusSeconds(60))
                    || issuedAt.isBefore(now.minusSeconds(24 * 60 * 60)) || expiresAt.isAfter(issuedAt.plusSeconds(3600))) {
                throw new IllegalArgumentException("Category clear approval is expired or outside its allowed window");
            }
            java.util.UUID.fromString(fields[6]);
            PublicKey publicKey = KeyFactory.getInstance("Ed25519").generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(encodedPublicKey)));
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(publicKey);
            verifier.update(payloadBytes);
            if (!verifier.verify(signatureBytes)) {
                throw new IllegalArgumentException("Category clear approval signature is invalid");
            }
            return new Approval(CryptoSupport.sha256(publicKey.getEncoded()),
                    CryptoSupport.sha256(canonicalToken.getBytes(StandardCharsets.US_ASCII)));
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Category clear approval could not be verified", e);
        }
    }

    public record Approval(byte[] keyFingerprint, byte[] tokenHash) {
        public Approval {
            keyFingerprint = Arrays.copyOf(keyFingerprint, keyFingerprint.length);
            tokenHash = Arrays.copyOf(tokenHash, tokenHash.length);
        }

        @Override public byte[] keyFingerprint() {
            return Arrays.copyOf(keyFingerprint, keyFingerprint.length);
        }

        @Override public byte[] tokenHash() {
            return Arrays.copyOf(tokenHash, tokenHash.length);
        }
    }
}
