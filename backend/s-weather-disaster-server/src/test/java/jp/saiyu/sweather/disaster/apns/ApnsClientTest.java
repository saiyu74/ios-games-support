package jp.saiyu.sweather.disaster.apns;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import jp.saiyu.sweather.disaster.config.ClockIntegrityGuard;
import org.junit.jupiter.api.Test;

class ApnsClientTest {
    @Test
    void clockFailureImmediatelyBeforeSendPreventsNetworkCall() throws Exception {
        HttpClient http = mock(HttpClient.class);
        ApnsJwtProvider jwt = mock(ApnsJwtProvider.class);
        when(jwt.checkedInstant()).thenThrow(new ClockIntegrityGuard.ClockIntegrityException("clock failure"));
        ApnsClient client = new ApnsClient(http, jwt, mock(SWeatherProperties.class));
        var request = new ApnsClient.PreparedRequest(HttpRequest.newBuilder(URI.create("https://example.test/"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), 1);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.send(request))
                .isInstanceOf(ClockIntegrityGuard.ClockIntegrityException.class);

        verifyNoInteractions(http);
    }

    @Test
    @SuppressWarnings("unchecked")
    void readsRetryAfterAndInvalidationTimestampFromApnsResponse() throws Exception {
        HttpClient http = mock(HttpClient.class);
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(429);
        when(response.body()).thenReturn("{\"reason\":\"TooManyRequests\",\"timestamp\":1234}");
        UUID responseId = UUID.randomUUID();
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of(
                        "Retry-After", List.of("75"), "apns-id", List.of(responseId.toString())),
                (name, value) -> true));
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(response);
        SWeatherProperties properties = mock(SWeatherProperties.class);
        ApnsJwtProvider jwt = mock(ApnsJwtProvider.class);
        when(jwt.checkedInstant()).thenReturn(Instant.parse("2026-08-19T00:00:00Z"));
        ApnsClient client = new ApnsClient(http, jwt, properties);
        var request = new ApnsClient.PreparedRequest(HttpRequest.newBuilder(URI.create("https://example.test/"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), 1);

        ApnsClient.Result result = client.send(request);

        assertThat(result.reason()).isEqualTo("TooManyRequests");
        assertThat(result.timestampMillis()).isEqualTo(1234);
        assertThat(result.retryAfterSeconds()).isEqualTo(75);
        assertThat(result.responseApnsId()).isEqualTo(responseId);
    }

    @Test
    void invalidationUsesTheGenerationCapturedInThePreparedRequest() {
        ApnsJwtProvider jwt = mock(ApnsJwtProvider.class);
        when(jwt.invalidateIfCurrent(7)).thenReturn(new ApnsJwtProvider.RefreshDecision(true, 0));
        ApnsClient client = new ApnsClient(mock(HttpClient.class), jwt, mock(SWeatherProperties.class));
        var request = new ApnsClient.PreparedRequest(HttpRequest.newBuilder(URI.create("https://example.test/"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), 7);

        assertThat(client.invalidateProviderToken(request).refreshAvailable()).isTrue();

        verify(jwt).invalidateIfCurrent(7);
    }

    @Test
    void prepareAddsValidatedCollapseAndCorrelationHeaders() {
        ApnsJwtProvider jwt = mock(ApnsJwtProvider.class);
        when(jwt.token()).thenReturn(new ApnsJwtProvider.ProviderToken("jwt", 3));
        SWeatherProperties properties = mock(SWeatherProperties.class);
        when(properties.apns()).thenReturn(new SWeatherProperties.Apns(true, "team", "key", "bundle", "key.p8",
                "production", 1, java.time.Duration.ofSeconds(15)));
        ApnsClient client = new ApnsClient(mock(HttpClient.class), jwt, properties);
        UUID apnsId = UUID.randomUUID();

        ApnsClient.PreparedRequest prepared = client.prepare("a".repeat(64), "{}", apnsId,
                "event.initial", 123);

        assertThat(prepared.request().headers().firstValue("apns-collapse-id")).contains("event.initial");
        assertThat(prepared.request().headers().firstValue("apns-id")).contains(apnsId.toString());
        assertThat(prepared.apnsId()).isEqualTo(apnsId);
    }
}
