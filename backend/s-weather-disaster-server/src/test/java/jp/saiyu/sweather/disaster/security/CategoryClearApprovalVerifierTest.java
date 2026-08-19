package jp.saiyu.sweather.disaster.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;
import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import jp.saiyu.sweather.disaster.domain.DisasterKind;
import org.junit.jupiter.api.Test;

class CategoryClearApprovalVerifierTest {
    private final Instant now = Instant.parse("2026-08-19T00:00:00Z");

    @Test
    void verifiesIndependentRoleAndActiveHaltBinding() throws Exception {
        KeyPair operator = keyPair();
        KeyPair approver = keyPair();
        byte[] sourceHash = CryptoSupport.sha256("source".getBytes(StandardCharsets.UTF_8));
        var verifier = new CategoryClearApprovalVerifier(publicKey(operator), publicKey(approver),
                Clock.fixed(now, ZoneOffset.UTC));

        var first = verifier.verifyOperator(token(operator, "operator", sourceHash, now.plusSeconds(600)),
                DisasterKind.earthquake, sourceHash);
        var second = verifier.verifyApprover(token(approver, "approver", sourceHash, now.plusSeconds(600)),
                DisasterKind.earthquake, sourceHash);

        assertThat(first.keyFingerprint()).isNotEqualTo(second.keyFingerprint());
        assertThat(first.tokenHash()).hasSize(32);
    }

    @Test
    void rejectsWrongRoleHaltAndExpiry() throws Exception {
        KeyPair operator = keyPair();
        KeyPair approver = keyPair();
        byte[] sourceHash = CryptoSupport.sha256("source".getBytes(StandardCharsets.UTF_8));
        byte[] otherHash = CryptoSupport.sha256("other".getBytes(StandardCharsets.UTF_8));
        var verifier = new CategoryClearApprovalVerifier(publicKey(operator), publicKey(approver),
                Clock.fixed(now, ZoneOffset.UTC));

        assertThatThrownBy(() -> verifier.verifyOperator(
                token(operator, "approver", sourceHash, now.plusSeconds(600)),
                DisasterKind.earthquake, sourceHash)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> verifier.verifyOperator(
                token(operator, "operator", otherHash, now.plusSeconds(600)),
                DisasterKind.earthquake, sourceHash)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> verifier.verifyOperator(
                token(operator, "operator", sourceHash, now.minusSeconds(1)),
                DisasterKind.earthquake, sourceHash)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsAlternativeBase64EncodingOfTheSameSignedApproval() throws Exception {
        KeyPair operator = keyPair();
        KeyPair approver = keyPair();
        byte[] sourceHash = CryptoSupport.sha256("source".getBytes(StandardCharsets.UTF_8));
        var verifier = new CategoryClearApprovalVerifier(publicKey(operator), publicKey(approver),
                Clock.fixed(now, ZoneOffset.UTC));
        String canonical = token(operator, "operator", sourceHash, now.plusSeconds(600));

        assertThatThrownBy(() -> verifier.verifyOperator(canonical + "==", DisasterKind.earthquake, sourceHash))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("canonical");
    }

    @Test
    void rejectsExpiryAtOrBeforeIssuedAt() throws Exception {
        KeyPair operator = keyPair();
        KeyPair approver = keyPair();
        byte[] sourceHash = CryptoSupport.sha256("source".getBytes(StandardCharsets.UTF_8));
        var verifier = new CategoryClearApprovalVerifier(publicKey(operator), publicKey(approver),
                Clock.fixed(now, ZoneOffset.UTC));

        assertThatThrownBy(() -> verifier.verifyOperator(
                token(operator, "operator", sourceHash, now.plusSeconds(30), now.plusSeconds(10)),
                DisasterKind.earthquake, sourceHash)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> verifier.verifyOperator(
                token(operator, "operator", sourceHash, now, now),
                DisasterKind.earthquake, sourceHash)).isInstanceOf(IllegalArgumentException.class);
    }

    private String token(KeyPair pair, String role, byte[] sourceHash, Instant expiresAt) throws Exception {
        return token(pair, role, sourceHash, now, expiresAt);
    }

    private String token(KeyPair pair, String role, byte[] sourceHash, Instant issuedAt,
                         Instant expiresAt) throws Exception {
        String payload = "v1|" + role + "|earthquake|" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(sourceHash) + "|" + expiresAt.getEpochSecond() + "|" + issuedAt.getEpochSecond()
                + "|" + UUID.randomUUID();
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate());
        signer.update(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign());
    }

    private KeyPair keyPair() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    private String publicKey(KeyPair pair) {
        return Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
    }
}
