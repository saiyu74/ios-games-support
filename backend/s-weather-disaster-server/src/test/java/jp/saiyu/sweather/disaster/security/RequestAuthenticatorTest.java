package jp.saiyu.sweather.disaster.security;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import jakarta.servlet.http.HttpServletRequest;
import jp.saiyu.sweather.disaster.api.ApiException;
import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.TransactionStatus;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

class RequestAuthenticatorTest {
    @Test
    void productionDelegatesToReviewedVerifier() {
        SWeatherProperties properties = mock(SWeatherProperties.class);
        when(properties.security()).thenReturn(new SWeatherProperties.Security("", "", "", "", "bundle",
                "production", ""));
        AppAttestVerifier verifier = mock(AppAttestVerifier.class);
        when(verifier.isProductionReady()).thenReturn(true);
        @SuppressWarnings("unchecked") ObjectProvider<AppAttestVerifier> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(verifier);
        HttpServletRequest request = mock(HttpServletRequest.class);
        UUID installationId = UUID.randomUUID();
        when(verifier.verify(request)).thenReturn(new AppAttestVerifier.VerifiedContext(
                installationId, "production", "key-hash", "challenge-hash"));

        new RequestAuthenticator(properties, provider, transactions())
                .requireAuthenticated(request, installationId);

        verify(verifier).verify(request);
    }

    @Test
    void productionFailsClosedWhenVerifierIsUnavailable() {
        SWeatherProperties properties = mock(SWeatherProperties.class);
        when(properties.security()).thenReturn(new SWeatherProperties.Security("", "", "", "", "bundle",
                "production", ""));
        @SuppressWarnings("unchecked") ObjectProvider<AppAttestVerifier> provider = mock(ObjectProvider.class);

        assertThatThrownBy(() -> new RequestAuthenticator(properties, provider, transactions())
                .requireAuthenticated(mock(HttpServletRequest.class), UUID.randomUUID()))
                .isInstanceOfSatisfying(ApiException.class,
                        error -> org.assertj.core.api.Assertions.assertThat(error.status())
                                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void registrationChecksExactCompletedReplayBeforeVerifierRejectsConsumedChallenge() {
        SWeatherProperties properties = mock(SWeatherProperties.class);
        when(properties.security()).thenReturn(new SWeatherProperties.Security("", "", "", "", "bundle",
                "production", ""));
        AppAttestVerifier verifier = mock(AppAttestVerifier.class);
        when(verifier.isProductionReady()).thenReturn(true);
        @SuppressWarnings("unchecked") ObjectProvider<AppAttestVerifier> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(verifier);
        HttpServletRequest request = mock(HttpServletRequest.class);
        UUID installationId = UUID.randomUUID();
        var context = new AppAttestVerifier.VerifiedContext(
                installationId, "production", "key-hash", "challenge-hash");
        AtomicBoolean replayChecked = new AtomicBoolean();
        when(verifier.verifyRegistration(eq(request), any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked") java.util.function.Predicate<AppAttestVerifier.VerifiedContext> lookup =
                    invocation.getArgument(1);
            replayChecked.set(lookup.test(context));
            return context;
        });

        String result = new RequestAuthenticator(properties, provider, transactions())
                .authenticatedRegistration(request, installationId, candidate -> true, candidate -> "replayed");

        org.assertj.core.api.Assertions.assertThat(result).isEqualTo("replayed");
        org.assertj.core.api.Assertions.assertThat(replayChecked).isTrue();
        verify(verifier, never()).verify(request);
    }

    @Test
    void registrationFailsClosedWhenVerifierOmitsReplayLookup() {
        SWeatherProperties properties = mock(SWeatherProperties.class);
        when(properties.security()).thenReturn(new SWeatherProperties.Security("", "", "", "", "bundle",
                "production", ""));
        AppAttestVerifier verifier = mock(AppAttestVerifier.class);
        when(verifier.isProductionReady()).thenReturn(true);
        @SuppressWarnings("unchecked") ObjectProvider<AppAttestVerifier> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(verifier);
        UUID installationId = UUID.randomUUID();
        when(verifier.verifyRegistration(any(), any())).thenReturn(new AppAttestVerifier.VerifiedContext(
                installationId, "production", "key-hash", "challenge-hash"));

        assertThatThrownBy(() -> new RequestAuthenticator(properties, provider, transactions())
                .authenticatedRegistration(mock(HttpServletRequest.class), installationId,
                        candidate -> false, candidate -> "created"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("omitted");
    }

    @SuppressWarnings("unchecked")
    private TransactionTemplate transactions() {
        TransactionTemplate transactions = mock(TransactionTemplate.class);
        when(transactions.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        return transactions;
    }
}
