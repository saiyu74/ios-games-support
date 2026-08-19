package jp.saiyu.sweather.disaster.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import java.util.function.Predicate;

/** Production extension point. Implementations must validate attestation/assertion, challenge and replay counter. */
public interface AppAttestVerifier {
    boolean isProductionReady();
    VerifiedContext verify(HttpServletRequest request);

    /**
     * Verifies initial attestation. Implementations must parse and cryptographically validate the attestation first,
     * then call {@code completedReplayMatches} before rejecting an already-consumed challenge. A true result permits
     * only that exact completed registration replay; otherwise the unused challenge must be validated and consumed.
     * All verifier state changes and the callback run in the caller's database transaction.
     */
    VerifiedContext verifyRegistration(HttpServletRequest request,
                                       Predicate<VerifiedContext> completedReplayMatches);

    record VerifiedContext(UUID installationId, String environment,
                           String keyIdFingerprint, String challengeFingerprint) {}
}
