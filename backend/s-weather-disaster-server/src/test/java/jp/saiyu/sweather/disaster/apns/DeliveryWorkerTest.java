package jp.saiyu.sweather.disaster.apns;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.time.Instant;
import java.time.Clock;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import jp.saiyu.sweather.disaster.config.StartupReadiness;
import jp.saiyu.sweather.disaster.config.ClockIntegrityGuard;
import jp.saiyu.sweather.disaster.crypto.TokenProtector;
import jp.saiyu.sweather.disaster.persistence.DeliveryJobRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.TransactionStatus;
import org.mockito.InOrder;
import java.util.stream.Stream;

class DeliveryWorkerTest {
    private final DeliveryJobRepository jobs = mock(DeliveryJobRepository.class);
    private final SWeatherProperties properties = mock(SWeatherProperties.class);
    private final ApnsClient apns = mock(ApnsClient.class);
    private final TokenProtector tokens = mock(TokenProtector.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final Instant now = Instant.parse("2026-08-19T00:00:00Z");
    private final DeliveryWorker worker;
    private final StartupReadiness startupReadiness = new StartupReadiness();

    DeliveryWorkerTest() {
        when(properties.apns()).thenReturn(new SWeatherProperties.Apns(true, "team", "key", "bundle", "key.p8",
                "production", 2, Duration.ofSeconds(15)));
        when(apns.isProviderClockHealthy()).thenReturn(true);
        when(apns.checkedInstant()).thenReturn(now);
        when(apns.auditTime()).thenReturn(new ApnsJwtProvider.AuditTime(now, true));
        when(transactions.execute(any(TransactionCallback.class))).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        doAnswer(invocation -> {
            Consumer<TransactionStatus> callback = invocation.getArgument(0);
            callback.accept(mock(TransactionStatus.class));
            return null;
        }).when(transactions).executeWithoutResult(any());
        AtomicInteger sequence = new AtomicInteger();
        when(jobs.startAttempt(any(), nullable(UUID.class), anyLong(), any(), any())).thenAnswer(invocation ->
                new DeliveryJobRepository.DeliveryAttempt(UUID.randomUUID(), sequence.incrementAndGet()));
        Executor direct = Runnable::run;
        startupReadiness.onApplicationReady();
        worker = new DeliveryWorker(jobs, apns, tokens, properties,
                transactions, direct, startupReadiness);
    }

    @Test
    void permanentProviderErrorHaltsSenderAndMakesHealthDown() {
        var dispatch = dispatch(3);
        worker.classify(dispatch, new ApnsClient.Result(403, "InvalidProviderToken", null, null), now);

        verify(jobs).failed(dispatch, 403, "InvalidProviderToken", null, now);
        assertThat(worker.isHalted()).isTrue();
        var health = new ApnsSenderHealthIndicator(worker, properties, startupReadiness).health();
        assertThat(health.getStatus().getCode()).isEqualTo("DOWN");
        assertThat(health.getDetails()).containsEntry("enabled", true)
                .containsEntry("halted", true)
                .containsEntry("workerCount", 2)
                .containsEntry("requestTimeout", "PT15S");
    }

    @Test
    void healthySenderReportsItsEffectiveExecutionConfiguration() {
        var health = new ApnsSenderHealthIndicator(worker, properties, startupReadiness).health();

        assertThat(health.getStatus().getCode()).isEqualTo("UP");
        assertThat(health.getDetails()).containsEntry("enabled", true)
                .containsEntry("halted", false)
                .containsEntry("workerCount", 2)
                .containsEntry("requestTimeout", "PT15S");
    }

    @Test
    void clockFailureMakesHealthDownAndStopsClaiming() {
        when(apns.isProviderClockHealthy()).thenReturn(false);
        when(apns.checkedInstant()).thenThrow(new ClockIntegrityGuard.ClockIntegrityException("clock failure"));

        worker.tick();
        worker.recover();
        var health = new ApnsSenderHealthIndicator(worker, properties, startupReadiness).health();

        verify(jobs, never()).claim(anyString(), any(), any());
        verify(jobs, never()).recover(any());
        assertThat(health.getStatus().getCode()).isEqualTo("DOWN");
        assertThat(health.getDetails()).containsEntry("reason", "clock_integrity_failure")
                .containsEntry("halted", true);
    }

    @Test
    void recoveryUsesTheExactInstantReturnedByTheIntegrityCheck() {
        worker.recover();

        verify(jobs).recover(now);
        verify(apns, atLeastOnce()).checkedInstant();
    }

    @Test
    void clockJumpAfterTickButBeforeWorkerExecutionPreventsClaim() {
        java.util.concurrent.atomic.AtomicReference<Runnable> queued = new java.util.concurrent.atomic.AtomicReference<>();
        DeliveryWorker delayedWorker = new DeliveryWorker(jobs, apns, tokens, properties,
                transactions, queued::set, startupReadiness);

        delayedWorker.tick();
        when(apns.checkedInstant()).thenThrow(new ClockIntegrityGuard.ClockIntegrityException("clock failure"));
        queued.get().run();

        verify(jobs, never()).claim(anyString(), any(), any());
    }

    @Test
    void clockFailureImmediatelyAfterClaimRequeuesWithoutConsumingAttempt() throws Exception {
        var dispatch = dispatch(1);
        var claim = new DeliveryJobRepository.Claim(dispatch.jobId(), dispatch.claimToken(), UUID.randomUUID(), 1,
                dispatch.deviceId(), UUID.randomUUID(), 1, dispatch.payload(), dispatch.expirationAt());
        when(jobs.claim(anyString(), eq(now), any())).thenReturn(Optional.of(claim));
        when(apns.checkedInstant()).thenReturn(now)
                .thenThrow(new ClockIntegrityGuard.ClockIntegrityException("clock failure"));

        worker.deliverOne();

        verify(jobs).deferClaimedBeforeTransport(claim, "clock_integrity_failure");
        verify(jobs, never()).beginDispatch(any(), any());
        verify(apns, never()).send(any());
    }

    @Test
    void clockFailureImmediatelyBeforeHttpSendSafelyReturnsJobToQueue() throws Exception {
        var dispatch = dispatch(1);
        var request = mock(ApnsClient.PreparedRequest.class);
        when(request.apnsId()).thenReturn(dispatch.apnsId());
        when(request.providerTokenGeneration()).thenReturn(4L);
        when(apns.send(request)).thenThrow(new ClockIntegrityGuard.ClockIntegrityException("clock failure"));

        assertThatThrownBy(() -> worker.sendWithProviderRefresh(dispatch, "token", request))
                .isInstanceOf(ClockIntegrityGuard.ClockIntegrityException.class);

        verify(jobs).deferBeforeTransport(eq(dispatch), any(), eq("clock_integrity_failure"));
        verify(jobs, never()).completeAttemptTransportUnknown(any(), anyString(), any());
    }

    @Test
    void clockFailureBeforeStreamStartReturnsJobWithoutConsumingAttempt() throws Exception {
        var dispatch = dispatch(1);
        when(tokens.reveal(dispatch.deviceId(), dispatch.environment(), dispatch.bundleId(),
                dispatch.encryptedToken())).thenReturn("a".repeat(64));
        when(apns.prepare(anyString(), anyString(), any(), anyString(), anyLong()))
                .thenThrow(new ClockIntegrityGuard.ClockIntegrityException("clock failure"));
        var claim = new DeliveryJobRepository.Claim(dispatch.jobId(), dispatch.claimToken(), UUID.randomUUID(), 1,
                dispatch.deviceId(), UUID.randomUUID(), 1, dispatch.payload(), dispatch.expirationAt());
        when(jobs.claim(anyString(), eq(now), any())).thenReturn(Optional.of(claim));
        when(jobs.beginDispatch(claim, now)).thenReturn(Optional.of(dispatch));

        worker.deliverOne();

        verify(jobs).deferLocalFailure(dispatch, "clock_integrity_failure");
        verify(jobs, never()).localFailure(any(), anyString(), any());
        verify(apns, never()).send(any());
    }

    @Test
    void clockFailureWhileRecordingPreparationErrorRequeuesWithoutConsumingAttempt() throws Exception {
        var dispatch = dispatch(1);
        var claim = new DeliveryJobRepository.Claim(dispatch.jobId(), dispatch.claimToken(), UUID.randomUUID(), 1,
                dispatch.deviceId(), UUID.randomUUID(), 1, dispatch.payload(), dispatch.expirationAt());
        when(jobs.claim(anyString(), eq(now), any())).thenReturn(Optional.of(claim));
        when(jobs.beginDispatch(claim, now)).thenReturn(Optional.of(dispatch));
        when(tokens.reveal(dispatch.deviceId(), dispatch.environment(), dispatch.bundleId(),
                dispatch.encryptedToken())).thenThrow(new IllegalStateException("decrypt failure"));
        when(apns.checkedInstant()).thenReturn(now, now)
                .thenThrow(new ClockIntegrityGuard.ClockIntegrityException("clock failure"));

        worker.deliverOne();

        verify(jobs).deferLocalFailure(dispatch, "clock_integrity_failure");
        verify(jobs, never()).localFailure(any(), anyString(), any());
        verify(apns, never()).send(any());
    }

    @Test
    void clockFailureAfterRecordedExpiredTokenResponseRemainsRecoverableAndKnown() throws Exception {
        var dispatch = dispatch(1);
        var claim = new DeliveryJobRepository.Claim(dispatch.jobId(), dispatch.claimToken(), UUID.randomUUID(), 1,
                dispatch.deviceId(), UUID.randomUUID(), 1, dispatch.payload(), dispatch.expirationAt());
        var prepared = mock(ApnsClient.PreparedRequest.class);
        when(prepared.apnsId()).thenReturn(dispatch.apnsId());
        when(prepared.providerTokenGeneration()).thenReturn(9L);
        when(jobs.claim(anyString(), eq(now), any())).thenReturn(Optional.of(claim));
        when(jobs.beginDispatch(claim, now)).thenReturn(Optional.of(dispatch));
        when(jobs.commitStreamStart(dispatch, now)).thenReturn(true);
        when(tokens.reveal(dispatch.deviceId(), dispatch.environment(), dispatch.bundleId(),
                dispatch.encryptedToken())).thenReturn("a".repeat(64));
        when(apns.prepare(anyString(), anyString(), any(), anyString(), anyLong())).thenReturn(prepared);
        when(apns.send(prepared)).thenReturn(new ApnsClient.Result(403, "ExpiredProviderToken", null, null));
        when(apns.invalidateProviderToken(prepared))
                .thenThrow(new ClockIntegrityGuard.ClockIntegrityException("clock failure"));

        worker.deliverOne();

        verify(jobs).recordRejectedAttemptAndContinue(eq(dispatch), any(), eq(403),
                eq("ExpiredProviderToken"), isNull(), eq(now), eq(Duration.ofSeconds(45)));
        verify(jobs, never()).unknown(any(), anyString(), any());
        verify(jobs, never()).localFailure(any(), anyString(), any());
    }

    @Test
    void knownAcceptedResponseIsPausedWithTrustedAuditTimeAfterClockFailure() throws Exception {
        Instant auditTime = now.plusSeconds(2);
        var dispatch = dispatch(1);
        var claim = new DeliveryJobRepository.Claim(dispatch.jobId(), dispatch.claimToken(), UUID.randomUUID(), 1,
                dispatch.deviceId(), UUID.randomUUID(), 1, dispatch.payload(), dispatch.expirationAt());
        var prepared = mock(ApnsClient.PreparedRequest.class);
        when(prepared.apnsId()).thenReturn(dispatch.apnsId());
        when(prepared.providerTokenGeneration()).thenReturn(9L);
        when(jobs.claim(anyString(), eq(now), any())).thenReturn(Optional.of(claim));
        when(jobs.beginDispatch(claim, now)).thenReturn(Optional.of(dispatch));
        when(jobs.commitStreamStart(dispatch, now)).thenReturn(true);
        when(tokens.reveal(dispatch.deviceId(), dispatch.environment(), dispatch.bundleId(),
                dispatch.encryptedToken())).thenReturn("a".repeat(64));
        when(apns.prepare(anyString(), anyString(), any(), anyString(), anyLong())).thenReturn(prepared);
        when(apns.send(prepared)).thenReturn(new ApnsClient.Result(200, null, null, null, dispatch.apnsId()));
        when(apns.auditTime()).thenReturn(new ApnsJwtProvider.AuditTime(auditTime, false));

        worker.deliverOne();

        verify(jobs).pauseKnownResponse(eq(dispatch), any(), eq(200), isNull(), eq(dispatch.apnsId()), isNull(),
                isNull(), eq(auditTime));
        verify(jobs, never()).accepted(any(), anyInt(), any(), any(), any());
        verify(jobs, never()).retry(any(), anyInt(), any(), any(), any(), any());
        verify(jobs, never()).unknown(any(), anyString(), any());
    }

    @ParameterizedTest
    @MethodSource("clockPausedResponses")
    void allKnownResponsesRemainAuditedButUnclassifiedWhileClockIsUnhealthy(ApnsClient.Result response)
            throws Exception {
        Instant auditTime = now.plusSeconds(2);
        var dispatch = dispatch(1);
        ApnsClient.Result effective = response.status() == 200
                ? new ApnsClient.Result(200, null, null, null, dispatch.apnsId()) : response;
        var request = mock(ApnsClient.PreparedRequest.class);
        when(request.apnsId()).thenReturn(dispatch.apnsId());
        when(request.providerTokenGeneration()).thenReturn(3L);
        when(apns.send(request)).thenReturn(effective);
        when(apns.auditTime()).thenReturn(new ApnsJwtProvider.AuditTime(auditTime, false));

        DeliveryWorker.AuditedResponse audited = worker.sendWithProviderRefresh(dispatch, "token", request);
        transactions.executeWithoutResult(status -> jobs.pauseKnownResponse(dispatch, audited.attempt(),
                effective.status(), effective.reason(), effective.responseApnsId(), effective.timestampMillis(),
                effective.retryAfterSeconds(), audited.completedAt()));

        verify(jobs).pauseKnownResponse(eq(dispatch), any(), eq(effective.status()), eq(effective.reason()),
                eq(effective.responseApnsId()), eq(effective.timestampMillis()), eq(effective.retryAfterSeconds()),
                eq(auditTime));
        verify(apns, never()).invalidateProviderToken(any());
        verify(jobs, never()).accepted(any(), anyInt(), any(), any(), any());
        verify(jobs, never()).failed(any(), anyInt(), any(), any(), any());
        verify(jobs, never()).retry(any(), anyInt(), any(), any(), any(), any());
    }

    @Test
    void syntheticProviderRefreshLimitIsPausedWithoutAnAttemptWhenClockFailsBeforeFinalization() throws Exception {
        Instant auditTime = now.plusSeconds(2);
        var dispatch = dispatch(1);
        var claim = new DeliveryJobRepository.Claim(dispatch.jobId(), dispatch.claimToken(), UUID.randomUUID(), 1,
                dispatch.deviceId(), UUID.randomUUID(), 1, dispatch.payload(), dispatch.expirationAt());
        var prepared = mock(ApnsClient.PreparedRequest.class);
        when(prepared.apnsId()).thenReturn(dispatch.apnsId());
        when(prepared.providerTokenGeneration()).thenReturn(3L);
        when(jobs.claim(anyString(), any(), any())).thenReturn(Optional.of(claim));
        when(jobs.beginDispatch(claim, now)).thenReturn(Optional.of(dispatch));
        when(jobs.commitStreamStart(dispatch, now)).thenReturn(true);
        when(tokens.reveal(dispatch.deviceId(), dispatch.environment(), dispatch.bundleId(),
                dispatch.encryptedToken())).thenReturn("a".repeat(64));
        when(apns.prepare(anyString(), anyString(), any(), anyString(), anyLong())).thenReturn(prepared);
        when(apns.send(prepared)).thenReturn(new ApnsClient.Result(403, "ExpiredProviderToken", null, null, null));
        when(apns.invalidateProviderToken(prepared))
                .thenReturn(new ApnsJwtProvider.RefreshDecision(false, 60));
        when(apns.auditTime()).thenReturn(
                new ApnsJwtProvider.AuditTime(now, true),
                new ApnsJwtProvider.AuditTime(auditTime, false));

        worker.deliverOne();

        verify(jobs).pauseKnownResponse(dispatch, null, 429, "TooManyProviderTokenUpdates", null, null, 60L,
                auditTime);
        verify(jobs, never()).unknown(any(), anyString(), any());
        verify(jobs, never()).retry(any(), anyInt(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @MethodSource("clockPausedResponsesAndDirections")
    @SuppressWarnings("unchecked")
    void realWallClockJumpAfterEachHttpResponseProducesADegradedAudit(ApnsClient.Result fixture,
                                                                       Duration wallJump) throws Exception {
        MutableClock wall = new MutableClock(now);
        AtomicLong monotonic = new AtomicLong();
        ApnsJwtProvider provider = spy(new ApnsJwtProvider(properties, wall, monotonic::get));
        HttpClient http = mock(HttpClient.class);
        HttpResponse<String> httpResponse = mock(HttpResponse.class);
        var dispatch = dispatch(1);
        UUID responseId = fixture.status() == 200 ? dispatch.apnsId() : fixture.responseApnsId();
        when(httpResponse.statusCode()).thenReturn(fixture.status());
        String body = fixture.reason() == null ? "{}" : "{\"reason\":\"" + fixture.reason() + "\""
                + (fixture.timestampMillis() == null ? "" : ",\"timestamp\":" + fixture.timestampMillis()) + "}";
        when(httpResponse.body()).thenReturn(body);
        Map<String, List<String>> headers = new HashMap<>();
        headers.put("apns-id", List.of(responseId.toString()));
        if (fixture.retryAfterSeconds() != null) {
            headers.put("Retry-After", List.of(fixture.retryAfterSeconds().toString()));
        }
        when(httpResponse.headers()).thenReturn(HttpHeaders.of(headers, (name, value) -> true));
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(invocation -> {
            wall.advance(wallJump);
            monotonic.addAndGet(Duration.ofSeconds(1).toNanos());
            return httpResponse;
        });
        ApnsClient realClient = new ApnsClient(http, provider, properties);
        DeliveryWorker realWorker = new DeliveryWorker(jobs, realClient, tokens, properties,
                transactions, Runnable::run, startupReadiness);
        var request = new ApnsClient.PreparedRequest(HttpRequest.newBuilder(URI.create("https://example.test/"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), 3, dispatch.apnsId());

        DeliveryWorker.AuditedResponse audited = realWorker.sendWithProviderRefresh(dispatch, "token", request);

        assertThat(audited.clockHealthy()).isFalse();
        assertThat(audited.completedAt()).isEqualTo(now.plusSeconds(1));
        assertThat(audited.response().status()).isEqualTo(fixture.status());
        verify(provider, never()).invalidateIfCurrent(anyLong());
    }

    @ParameterizedTest
    @MethodSource("clockPausedResponses")
    void clockPausedResponsesAreClassifiedOnlyByHealthyRecovery(ApnsClient.Result response) {
        var dispatch = dispatch(1);
        ApnsClient.Result effective = response.status() == 200
                ? new ApnsClient.Result(200, null, null, null, dispatch.apnsId()) : response;
        var paused = new DeliveryJobRepository.PausedResponse(dispatch, effective.status(), effective.reason(),
                effective.timestampMillis(), effective.retryAfterSeconds(), effective.responseApnsId());
        when(jobs.lockNextClockPausedResponse()).thenReturn(Optional.of(paused), Optional.empty());

        worker.recover();

        switch (effective.status()) {
            case 200 -> verify(jobs).accepted(dispatch, 200, null, dispatch.apnsId(), now);
            case 403 -> verify(jobs).retry(dispatch, 403, "ExpiredProviderToken", effective.responseApnsId(), now,
                    Duration.ZERO);
            case 410 -> {
                verify(jobs).failed(dispatch, 410, "Unregistered", effective.responseApnsId(), now);
                verify(jobs).disableInstallationIfTokenVersion(dispatch.deviceId(), dispatch.tokenVersion(),
                        Instant.ofEpochMilli(effective.timestampMillis()), now);
            }
            case 429 -> verify(jobs).retry(dispatch, 429, "TooManyRequests", effective.responseApnsId(), now,
                    Duration.ofSeconds(effective.retryAfterSeconds()));
            case 503 -> verify(jobs).retry(dispatch, 503, "ServiceUnavailable", effective.responseApnsId(), now,
                    Duration.ofMinutes(5));
            default -> throw new AssertionError("unexpected fixture");
        }
    }

    private static Stream<Arguments> clockPausedResponses() {
        return clockPausedFixtures().stream().map(Arguments::of);
    }

    private static Stream<Arguments> clockPausedResponsesAndDirections() {
        return clockPausedFixtures().stream().flatMap(response -> Stream.of(
                Arguments.of(response, Duration.ofMinutes(2)),
                Arguments.of(response, Duration.ofMinutes(-2))));
    }

    private static List<ApnsClient.Result> clockPausedFixtures() {
        UUID responseId = UUID.randomUUID();
        return List.of(
                new ApnsClient.Result(200, null, null, null, responseId),
                new ApnsClient.Result(403, "ExpiredProviderToken", null, null, responseId),
                new ApnsClient.Result(410, "Unregistered", 1L, null, responseId),
                new ApnsClient.Result(429, "TooManyRequests", null, 75L, responseId),
                new ApnsClient.Result(503, "ServiceUnavailable", null, null, responseId));
    }

    private static final class MutableClock extends Clock {
        private Instant instant;
        private MutableClock(Instant instant) { this.instant = instant; }
        private void advance(Duration duration) { instant = instant.plus(duration); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }

    @Test
    void senderAndHealthRemainBlockedUntilApplicationIsReady() {
        StartupReadiness pending = new StartupReadiness();
        DeliveryWorker pendingWorker = new DeliveryWorker(jobs, apns, mock(TokenProtector.class), properties,
                transactions, Runnable::run, pending);

        pendingWorker.tick();
        pendingWorker.recover();

        verify(jobs, never()).claim(anyString(), any(), any());
        verify(jobs, never()).recover(any());
        var health = new ApnsSenderHealthIndicator(pendingWorker, properties, pending).health();
        assertThat(health.getStatus().getCode()).isEqualTo("DOWN");
        assertThat(health.getDetails()).containsEntry("reason", "startup_validation_pending");
    }

    @Test
    void staleTokenResponseUsesCapturedTokenVersion() {
        var dispatch = dispatch(7);
        worker.classify(dispatch, new ApnsClient.Result(410, "Unregistered", 1L, null), now);

        verify(jobs).failed(dispatch, 410, "Unregistered", null, now);
        verify(jobs).disableInstallationIfTokenVersion(dispatch.deviceId(), 7, Instant.ofEpochMilli(1), now);
    }

    @Test
    void missingUnregisteredTimestampDoesNotDisablePossiblyRefreshedToken() {
        var dispatch = dispatch(7);
        worker.classify(dispatch, new ApnsClient.Result(410, "Unregistered", null, null), now);

        verify(jobs).failed(dispatch, 410, "Unregistered", null, now);
        verify(jobs, never()).disableInstallationIfTokenVersion(any(), anyLong(), any(), any());
    }

    @Test
    void transientProviderErrorIsRetried() {
        var dispatch = dispatch(2);
        worker.classify(dispatch, new ApnsClient.Result(503, "ServiceUnavailable", null, null), now);

        verify(jobs).retry(dispatch, 503, "ServiceUnavailable", null, now, Duration.ofMinutes(5));
    }

    @Test
    void retryAfterOverridesFallbackDelay() {
        var dispatch = dispatch(2);
        worker.classify(dispatch, new ApnsClient.Result(429, "TooManyRequests", null, 75L), now);

        verify(jobs).retry(dispatch, 429, "TooManyRequests", null, now, Duration.ofSeconds(75));
    }

    @Test
    void explicitIdleTimeoutIsRetriedWithTheSameJob() {
        var dispatch = dispatch(2);
        worker.classify(dispatch, new ApnsClient.Result(400, "IdleTimeout", null, null), now);

        verify(jobs).retry(dispatch, 400, "IdleTimeout", null, now, Duration.ofSeconds(60));
        verify(jobs, never()).failed(any(), anyInt(), any(), any(), any());
    }

    @Test
    void expiredProviderTokenRefreshesJwtAndRetriesExactlyOnce() throws Exception {
        var dispatch = dispatch(1);
        var first = mock(ApnsClient.PreparedRequest.class);
        var refreshed = mock(ApnsClient.PreparedRequest.class);
        when(apns.send(first)).thenReturn(new ApnsClient.Result(403, "ExpiredProviderToken", null, null));
        when(apns.invalidateProviderToken(first))
                .thenReturn(new ApnsJwtProvider.RefreshDecision(true, 0));
        when(apns.prepare("token", dispatch.payload(), dispatch.apnsId(), dispatch.collapseId(),
                dispatch.expirationAt().getEpochSecond()))
                .thenReturn(refreshed);
        when(apns.send(refreshed)).thenReturn(new ApnsClient.Result(200, null, null, null));

        DeliveryWorker.AuditedResponse audited = worker.sendWithProviderRefresh(dispatch, "token", first);

        assertThat(audited.response().status()).isEqualTo(200);
        assertThat(audited.attempt()).isNotNull();
        verify(apns).invalidateProviderToken(first);
        verify(apns, times(2)).send(any());
        InOrder auditOrder = inOrder(jobs, apns);
        auditOrder.verify(jobs).recordRejectedAttemptAndContinue(eq(dispatch), any(), eq(403),
                eq("ExpiredProviderToken"), isNull(), eq(now), eq(Duration.ofSeconds(45)));
        auditOrder.verify(apns).send(refreshed);
        verify(jobs, never()).completeAttemptResponse(any(), anyInt(), any(), any(), any(), any(), any());
    }

    @Test
    void staleExpiredResponseOnlyInvalidatesTheTokenGenerationItUsed() throws Exception {
        var dispatch = dispatch(1);
        var oldRequest = mock(ApnsClient.PreparedRequest.class);
        var currentRequest = mock(ApnsClient.PreparedRequest.class);
        var retryUsingCurrentToken = mock(ApnsClient.PreparedRequest.class);
        when(apns.send(oldRequest)).thenReturn(new ApnsClient.Result(403, "ExpiredProviderToken", null, null));
        when(apns.send(currentRequest)).thenReturn(new ApnsClient.Result(403, "ExpiredProviderToken", null, null));
        when(apns.invalidateProviderToken(oldRequest))
                .thenReturn(new ApnsJwtProvider.RefreshDecision(true, 0));
        when(apns.invalidateProviderToken(currentRequest))
                .thenReturn(new ApnsJwtProvider.RefreshDecision(true, 0));
        when(apns.prepare("token", dispatch.payload(), dispatch.apnsId(), dispatch.collapseId(),
                dispatch.expirationAt().getEpochSecond()))
                .thenReturn(retryUsingCurrentToken);
        when(apns.send(retryUsingCurrentToken)).thenReturn(new ApnsClient.Result(200, null, null, null));

        worker.sendWithProviderRefresh(dispatch, "token", oldRequest);
        worker.sendWithProviderRefresh(dispatch, "token", currentRequest);

        verify(apns).invalidateProviderToken(oldRequest);
        verify(apns).invalidateProviderToken(currentRequest);
        verify(apns, times(2)).prepare("token", dispatch.payload(), dispatch.apnsId(), dispatch.collapseId(),
                dispatch.expirationAt().getEpochSecond());
    }

    @Test
    void providerTokenIsNotRegeneratedInsideMinimumRefreshInterval() throws Exception {
        var dispatch = dispatch(1);
        var request = mock(ApnsClient.PreparedRequest.class);
        when(apns.send(request)).thenReturn(new ApnsClient.Result(403, "ExpiredProviderToken", null, null));
        when(apns.invalidateProviderToken(request))
                .thenReturn(new ApnsJwtProvider.RefreshDecision(false, 600));

        DeliveryWorker.AuditedResponse audited = worker.sendWithProviderRefresh(dispatch, "token", request);

        assertThat(audited.attempt()).isNull();
        assertThat(audited.response().reason()).isEqualTo("TooManyProviderTokenUpdates");
        assertThat(audited.response().retryAfterSeconds()).isEqualTo(600);
        verify(apns, never()).prepare(anyString(), anyString(), any(), anyString(), anyLong());
    }

    @Test
    void transportFailureIsRecordedAgainstTheStartedAttempt() throws Exception {
        var dispatch = dispatch(1);
        var request = mock(ApnsClient.PreparedRequest.class);
        when(request.apnsId()).thenReturn(dispatch.apnsId());
        when(request.providerTokenGeneration()).thenReturn(4L);
        when(apns.send(request)).thenThrow(new java.io.IOException("fixture"));

        assertThatThrownBy(() -> worker.sendWithProviderRefresh(dispatch, "token", request))
                .isInstanceOf(java.io.IOException.class);

        verify(jobs).startAttempt(dispatch, dispatch.apnsId(), 4L, now, Duration.ofSeconds(45));
        verify(jobs).completeAttemptTransportUnknown(any(), eq("IOException"), eq(now));
    }

    @Test
    void attemptLeaseTracksAConfiguredRequestTimeoutWithRecoveryMargin() throws Exception {
        when(properties.apns()).thenReturn(new SWeatherProperties.Apns(true, "team", "key", "bundle", "key.p8",
                "production", 2, Duration.ofSeconds(90)));
        var dispatch = dispatch(1);
        var request = mock(ApnsClient.PreparedRequest.class);
        when(request.apnsId()).thenReturn(dispatch.apnsId());
        when(request.providerTokenGeneration()).thenReturn(5L);
        when(apns.send(request)).thenReturn(new ApnsClient.Result(200, null, null, null, dispatch.apnsId()));

        worker.sendWithProviderRefresh(dispatch, "token", request);

        verify(jobs).startAttempt(dispatch, dispatch.apnsId(), 5L, now, Duration.ofSeconds(120));
    }

    @Test
    void acceptedResponseRequiresMatchingApnsId() {
        var dispatch = dispatch(1);
        worker.classify(dispatch, new ApnsClient.Result(200, null, null, null, dispatch.apnsId()), now);

        verify(jobs).accepted(dispatch, 200, null, dispatch.apnsId(), now);
    }

    @Test
    void missingOrMismatchedApnsIdIsOutcomeUnknown() {
        var dispatch = dispatch(1);
        UUID responseId = UUID.randomUUID();
        worker.classify(dispatch, new ApnsClient.Result(200, null, null, null, responseId), now);

        verify(jobs).unknown(dispatch, 200, "apns_id_missing_or_mismatch", responseId, now);
        verify(jobs, never()).accepted(any(), anyInt(), any(), any(), any());
    }

    private DeliveryJobRepository.Dispatch dispatch(long tokenVersion) {
        return new DeliveryJobRepository.Dispatch(UUID.randomUUID(), UUID.randomUUID(), "{}", now.plusSeconds(300),
                UUID.randomUUID(), UUID.randomUUID(), "production", "bundle", new byte[]{1}, tokenVersion, 2,
                UUID.randomUUID() + ".initial");
    }
}
