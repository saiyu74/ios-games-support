package jp.saiyu.sweather.disaster.security;

import jakarta.servlet.http.HttpServletRequest;
import jp.saiyu.sweather.disaster.api.ApiException;
import jp.saiyu.sweather.disaster.api.RecoveryAction;
import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public final class RequestAuthenticator {
    private static final String DEVELOPMENT_HEADER = "X-SWeather-Development-Proof";
    private final SWeatherProperties properties;
    private final ObjectProvider<AppAttestVerifier> productionVerifier;
    private final TransactionTemplate transactions;

    public RequestAuthenticator(SWeatherProperties properties, ObjectProvider<AppAttestVerifier> productionVerifier,
                                TransactionTemplate transactions) {
        this.properties = properties;
        this.productionVerifier = productionVerifier;
        this.transactions = transactions;
    }

    public <T> T authenticated(HttpServletRequest request, UUID expectedInstallationId,
                               Function<AppAttestVerifier.VerifiedContext, T> action) {
        AuthenticatedResult<T> result = transactions.execute(status -> {
            AppAttestVerifier.VerifiedContext context = verify(request, expectedInstallationId);
            try { return new AuthenticatedResult<>(action.apply(context), null); }
            catch (ApiException failure) { return new AuthenticatedResult<>(null, failure); }
        });
        if (result.failure() != null) throw result.failure();
        return result.value();
    }

    public <T> T authenticatedRegistration(HttpServletRequest request, UUID expectedInstallationId,
                                           Predicate<AppAttestVerifier.VerifiedContext> completedReplayMatches,
                                           Function<AppAttestVerifier.VerifiedContext, T> action) {
        AuthenticatedResult<T> result = transactions.execute(status -> {
            AppAttestVerifier.VerifiedContext context = verifyRegistration(
                    request, expectedInstallationId, completedReplayMatches);
            try { return new AuthenticatedResult<>(action.apply(context), null); }
            catch (ApiException failure) { return new AuthenticatedResult<>(null, failure); }
        });
        if (result.failure() != null) throw result.failure();
        return result.value();
    }

    public void requireAuthenticated(HttpServletRequest request, UUID expectedInstallationId) {
        authenticated(request, expectedInstallationId, context -> null);
    }

    private AppAttestVerifier.VerifiedContext verify(HttpServletRequest request, UUID expectedInstallationId) {
        var security = properties.security();
        if (!"development".equals(security.expectedEnvironment())) {
            AppAttestVerifier verifier = productionVerifier.getIfAvailable();
            if (verifier == null || !verifier.isProductionReady()) {
                throw ApiException.of(HttpStatus.SERVICE_UNAVAILABLE, "attestation_unavailable", RecoveryAction.retry,
                        "App Attest verification is unavailable");
            }
            AppAttestVerifier.VerifiedContext context = verifier.verify(request);
            requireBinding(context, expectedInstallationId, security.expectedEnvironment());
            return context;
        }
        String configured = security.developmentProof();
        String supplied = request.getHeader(DEVELOPMENT_HEADER);
        if (configured == null || configured.length() < 32 || supplied == null
                || !MessageDigest.isEqual(configured.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8))) {
            throw ApiException.of(HttpStatus.UNAUTHORIZED, "attestation_invalid", RecoveryAction.none,
                    "Development proof is invalid");
        }
        return new AppAttestVerifier.VerifiedContext(expectedInstallationId, security.expectedEnvironment(),
                "development", "development");
    }

    private AppAttestVerifier.VerifiedContext verifyRegistration(
            HttpServletRequest request, UUID expectedInstallationId,
            Predicate<AppAttestVerifier.VerifiedContext> completedReplayMatches) {
        var security = properties.security();
        if (!"development".equals(security.expectedEnvironment())) {
            AppAttestVerifier verifier = productionVerifier.getIfAvailable();
            if (verifier == null || !verifier.isProductionReady()) {
                throw ApiException.of(HttpStatus.SERVICE_UNAVAILABLE, "attestation_unavailable", RecoveryAction.retry,
                        "App Attest verification is unavailable");
            }
            AtomicBoolean replayLookupInvoked = new AtomicBoolean();
            AppAttestVerifier.VerifiedContext context = verifier.verifyRegistration(request, contextCandidate -> {
                if (!replayLookupInvoked.compareAndSet(false, true)) {
                    throw new IllegalStateException("Registration replay lookup may be invoked only once");
                }
                requireBinding(contextCandidate, expectedInstallationId, security.expectedEnvironment());
                return completedReplayMatches.test(contextCandidate);
            });
            if (!replayLookupInvoked.get()) {
                throw new IllegalStateException("Registration verifier omitted the required replay lookup");
            }
            requireBinding(context, expectedInstallationId, security.expectedEnvironment());
            return context;
        }
        AppAttestVerifier.VerifiedContext context = verify(request, expectedInstallationId);
        completedReplayMatches.test(context);
        return context;
    }

    private void requireBinding(AppAttestVerifier.VerifiedContext context, UUID installationId, String environment) {
        if (context == null || !installationId.equals(context.installationId())
                || !environment.equals(context.environment()) || blank(context.keyIdFingerprint())
                || blank(context.challengeFingerprint())) {
            throw ApiException.of(HttpStatus.UNAUTHORIZED, "attestation_invalid", RecoveryAction.none,
                    "App Attest binding is invalid");
        }
    }

    private boolean blank(String value) { return value == null || value.isBlank(); }

    private record AuthenticatedResult<T>(T value, ApiException failure) {}
}
