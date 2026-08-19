package jp.saiyu.sweather.disaster.apns;

import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import jp.saiyu.sweather.disaster.config.StartupReadiness;
import jp.saiyu.sweather.disaster.config.ClockIntegrityGuard;
import jp.saiyu.sweather.disaster.crypto.TokenProtector;
import jp.saiyu.sweather.disaster.persistence.DeliveryJobRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public final class DeliveryWorker {
    private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);
    private static final Duration LEASE = Duration.ofSeconds(45);
    private static final int MAX_PAUSED_RECONCILIATIONS = 100;
    private final DeliveryJobRepository jobs;
    private final ApnsClient apns;
    private final TokenProtector tokens;
    private final SWeatherProperties properties;
    private final TransactionTemplate transactions;
    private final Executor executor;
    private final StartupReadiness startupReadiness;
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicBoolean halted = new AtomicBoolean();

    public DeliveryWorker(DeliveryJobRepository jobs, ApnsClient apns, TokenProtector tokens,
                          SWeatherProperties properties, TransactionTemplate transactions,
                          @Qualifier("apnsExecutor") Executor executor,
                          StartupReadiness startupReadiness) {
        this.jobs = jobs; this.apns = apns; this.tokens = tokens; this.properties = properties;
        this.transactions = transactions; this.executor = executor;
        this.startupReadiness = startupReadiness;
    }

    @Scheduled(fixedDelayString = "${sweather.apns.poll-delay:1s}")
    public void tick() {
        if (!startupReadiness.isReady() || !properties.apns().enabled() || halted.get()
                || !apns.isProviderClockHealthy()) return;
        while (active.get() < Math.max(1, properties.apns().workerCount())) {
            int before = active.getAndIncrement();
            if (before >= properties.apns().workerCount()) { active.decrementAndGet(); return; }
            try {
                executor.execute(() -> { try { deliverOne(); } finally { active.decrementAndGet(); } });
            } catch (java.util.concurrent.RejectedExecutionException e) {
                active.decrementAndGet();
                log.warn("APNs executor rejected delivery task");
                return;
            }
        }
    }

    @Scheduled(fixedDelayString = "${sweather.apns.recovery-delay:30s}")
    public void recover() {
        if (!startupReadiness.isReady() || !properties.apns().enabled()) return;
        try {
            Instant now = apns.checkedInstant();
            int changed = transactions.execute(status -> jobs.recover(now));
            if (changed > 0) log.warn("Recovered {} APNs delivery jobs", changed);
            for (int i = 0; i < MAX_PAUSED_RECONCILIATIONS; i++) {
                Instant reconciliationTime = apns.checkedInstant();
                Boolean reconciled = transactions.execute(status -> {
                    var paused = jobs.lockNextClockPausedResponse();
                    if (paused.isEmpty()) return false;
                    reconcilePausedResponse(paused.get(), reconciliationTime);
                    return true;
                });
                if (!Boolean.TRUE.equals(reconciled)) break;
            }
        } catch (ClockIntegrityGuard.ClockIntegrityException invalidClock) {
            log.error("APNs recovery paused because server clock integrity failed");
        }
    }

    void deliverOne() {
        String worker = Thread.currentThread().getName();
        Instant claimTime;
        try {
            claimTime = apns.checkedInstant();
        } catch (ClockIntegrityGuard.ClockIntegrityException invalidClock) {
            return;
        }
        var claim = transactions.execute(status -> jobs.claim(worker, claimTime, LEASE));
        if (claim == null || claim.isEmpty()) return;
        Instant dispatchTime;
        try {
            dispatchTime = apns.checkedInstant();
        } catch (ClockIntegrityGuard.ClockIntegrityException invalidClock) {
            transactions.executeWithoutResult(status ->
                    jobs.deferClaimedBeforeTransport(claim.get(), "clock_integrity_failure"));
            log.error("APNs delivery claim released because provider clock integrity failed job={}",
                    claim.get().jobId());
            return;
        }
        var dispatch = transactions.execute(status -> jobs.beginDispatch(claim.get(), dispatchTime));
        if (dispatch == null || dispatch.isEmpty()) return;
        var job = dispatch.get();
        ApnsClient.PreparedRequest prepared;
        String token;
        try {
            token = tokens.reveal(job.deviceId(), job.environment(), job.bundleId(), job.encryptedToken());
            prepared = apns.prepare(token, job.payload(), job.apnsId(), job.collapseId(),
                    job.expirationAt().getEpochSecond());
            boolean started = transactions.execute(status -> jobs.commitStreamStart(job, apns.checkedInstant()));
            if (!started) return;
        } catch (ClockIntegrityGuard.ClockIntegrityException clockFailure) {
            transactions.executeWithoutResult(status -> jobs.deferLocalFailure(job, "clock_integrity_failure"));
            log.error("APNs delivery paused because provider clock integrity failed job={}", job.jobId());
            return;
        } catch (Exception e) {
            Instant failureTime;
            try {
                failureTime = apns.checkedInstant();
            } catch (ClockIntegrityGuard.ClockIntegrityException clockFailure) {
                transactions.executeWithoutResult(status -> jobs.deferLocalFailure(
                        job, "clock_integrity_failure"));
                log.error("APNs local preparation deferred because provider clock integrity failed job={}",
                        job.jobId());
                return;
            }
            transactions.executeWithoutResult(status ->
                    jobs.localFailure(job, e.getClass().getSimpleName(), failureTime));
            log.error("APNs local preparation failed job={} type={}", job.jobId(), e.getClass().getSimpleName());
            return;
        }
        try {
            AuditedResponse audited = sendWithProviderRefresh(job, token, prepared);
            ApnsJwtProvider.AuditTime finalizationClock = apns.auditTime();
            if (!audited.clockHealthy() || !finalizationClock.clockHealthy()) {
                Instant pausedAt = finalizationClock.clockHealthy() ? audited.completedAt()
                        : finalizationClock.instant();
                transactions.executeWithoutResult(status -> jobs.pauseKnownResponse(
                        job, audited.attempt(), audited.response().status(), audited.response().reason(),
                        audited.response().responseApnsId(), audited.response().timestampMillis(),
                        audited.response().retryAfterSeconds(), pausedAt));
                log.error("APNs response recorded for reconciliation after clock integrity failure job={}",
                        job.jobId());
                return;
            }
            transactions.executeWithoutResult(status -> {
                jobs.lockForFinalization(job, audited.attempt());
                if (audited.attempt() != null) recordResponse(audited, audited.completedAt());
                classify(job, audited.response(), audited.completedAt());
            });
        } catch (ClockIntegrityGuard.ClockIntegrityException clockFailure) {
            log.error("APNs delivery paused after a recorded provider rejection because clock integrity failed job={}",
                    job.jobId());
        } catch (Exception e) {
            ApnsJwtProvider.AuditTime auditTime = apns.auditTime();
            if (!auditTime.clockHealthy()) {
                log.error("APNs finalization failed while clock integrity was unavailable job={} type={}",
                        job.jobId(), e.getClass().getSimpleName());
                return;
            }
            transactions.executeWithoutResult(status -> jobs.unknown(
                    job, e.getClass().getSimpleName(), auditTime.instant()));
            log.warn("APNs outcome unknown job={} type={}", job.jobId(), e.getClass().getSimpleName());
        }
    }

    void classify(DeliveryJobRepository.Dispatch job, ApnsClient.Result result, Instant now) {
        if (result.status() == 200) {
            if (!job.apnsId().equals(result.responseApnsId())) {
                jobs.unknown(job, result.status(), "apns_id_missing_or_mismatch", result.responseApnsId(), now);
                return;
            }
            jobs.accepted(job, result.status(), result.reason(), result.responseApnsId(), now);
            return;
        }
        if (result.status() == 410 || "Unregistered".equals(result.reason())) {
            jobs.failed(job, result.status(), result.reason(), result.responseApnsId(), now);
            if (result.timestampMillis() != null) {
                jobs.disableInstallationIfTokenVersion(job.deviceId(), job.tokenVersion(),
                        Instant.ofEpochMilli(result.timestampMillis()), now);
            } else {
                log.error("APNs invalidation omitted timestamp job={} status={} reason={}",
                        job.jobId(), result.status(), result.reason());
            }
            return;
        }
        if ("BadDeviceToken".equals(result.reason())) {
            jobs.failed(job, result.status(), result.reason(), result.responseApnsId(), now);
            jobs.disableInstallationIfTokenVersion(job.deviceId(), job.tokenVersion(), null, now);
            return;
        }
        if (result.status() == 400 && "IdleTimeout".equals(result.reason())) {
            jobs.retry(job, result.status(), result.reason(), result.responseApnsId(), now,
                    retryDelay(job, result, now));
            return;
        }
        if (result.status() == 403 || result.status() == 404 || result.status() == 405) {
            jobs.failed(job, result.status(), result.reason(), result.responseApnsId(), now);
            halted.set(true);
            log.error("APNs sender halted status={} reason={}", result.status(), result.reason());
            return;
        }
        if (result.status() == 429 || result.status() >= 500) {
            jobs.retry(job, result.status(), result.reason(), result.responseApnsId(), now,
                    retryDelay(job, result, now));
            return;
        }
        jobs.failed(job, result.status(), result.reason(), result.responseApnsId(), now);
    }

    public boolean isHalted() { return halted.get(); }
    public boolean isClockHalted() { return !apns.isProviderClockHealthy(); }

    AuditedResponse sendWithProviderRefresh(DeliveryJobRepository.Dispatch job, String token,
                                            ApnsClient.PreparedRequest prepared) throws Exception {
        AuditedResponse first = sendAttempt(job, prepared);
        if (!first.clockHealthy()) return first;
        if (first.response().status() == 403 && "ExpiredProviderToken".equals(first.response().reason())) {
            transactions.executeWithoutResult(status -> jobs.recordRejectedAttemptAndContinue(
                    job, first.attempt(), first.response().status(), first.response().reason(),
                    first.response().responseApnsId(), first.completedAt(), requestLease()));
            ApnsJwtProvider.RefreshDecision refresh = apns.invalidateProviderToken(prepared);
            if (!refresh.refreshAvailable()) {
                return new AuditedResponse(null, new ApnsClient.Result(429, "TooManyProviderTokenUpdates", null,
                        refresh.retryAfterSeconds()), first.completedAt(), true);
            }
            return sendAttempt(job, apns.prepare(token, job.payload(), job.apnsId(), job.collapseId(),
                    job.expirationAt().getEpochSecond()));
        }
        return first;
    }

    private AuditedResponse sendAttempt(DeliveryJobRepository.Dispatch job,
                                        ApnsClient.PreparedRequest prepared) throws Exception {
        DeliveryJobRepository.DeliveryAttempt attempt = transactions.execute(status -> jobs.startAttempt(
                job, prepared.apnsId(), prepared.providerTokenGeneration(), apns.checkedInstant(), requestLease()));
        if (attempt == null) throw new IllegalStateException("APNs attempt could not be started");
        ApnsClient.Result response;
        try {
            response = apns.send(prepared);
        } catch (ClockIntegrityGuard.ClockIntegrityException clockFailure) {
            transactions.executeWithoutResult(status ->
                    jobs.deferBeforeTransport(job, attempt, "clock_integrity_failure"));
            throw clockFailure;
        } catch (Exception transportFailure) {
            try {
                ApnsJwtProvider.AuditTime auditTime = apns.auditTime();
                transactions.executeWithoutResult(status -> jobs.completeAttemptTransportUnknown(
                        attempt, transportFailure.getClass().getSimpleName(), auditTime.instant()));
            } catch (RuntimeException auditFailure) {
                transportFailure.addSuppressed(auditFailure);
            }
            throw transportFailure;
        }
        ApnsJwtProvider.AuditTime auditTime = apns.auditTime();
        return new AuditedResponse(attempt, response, auditTime.instant(), auditTime.clockHealthy());
    }

    private void recordResponse(AuditedResponse audited, Instant now) {
        jobs.completeAttemptResponse(audited.attempt(), audited.response().status(), audited.response().reason(),
                audited.response().responseApnsId(), audited.response().timestampMillis(),
                audited.response().retryAfterSeconds(), now);
    }

    record AuditedResponse(DeliveryJobRepository.DeliveryAttempt attempt, ApnsClient.Result response,
                           Instant completedAt, boolean clockHealthy) {}

    private void reconcilePausedResponse(DeliveryJobRepository.PausedResponse paused, Instant now) {
        ApnsClient.Result response = new ApnsClient.Result(paused.status(), paused.reason(), paused.timestampMillis(),
                paused.retryAfterSeconds(), paused.responseApnsId());
        if (response.status() == 403 && "ExpiredProviderToken".equals(response.reason())) {
            jobs.retry(paused.dispatch(), response.status(), response.reason(), response.responseApnsId(), now,
                    Duration.ZERO);
            return;
        }
        classify(paused.dispatch(), response, now);
    }

    private Duration requestLease() {
        Duration requestTimeout = properties.apns().requestTimeout();
        Duration withRecoveryMargin = requestTimeout.plusSeconds(30);
        return withRecoveryMargin.compareTo(LEASE) > 0 ? withRecoveryMargin : LEASE;
    }

    private Duration retryDelay(DeliveryJobRepository.Dispatch job, ApnsClient.Result result, Instant now) {
        Duration requested;
        if (result.retryAfterSeconds() != null) {
            requested = Duration.ofSeconds(Math.min(86_400, Math.max(1, result.retryAfterSeconds())));
        } else if ("TooManyProviderTokenUpdates".equals(result.reason())) {
            requested = Duration.ofMinutes(20);
        } else if (result.status() >= 500) {
            requested = Duration.ofMinutes(15);
        } else {
            long factor = 1L << Math.min(5, Math.max(0, job.attemptCount() - 1));
            requested = Duration.ofSeconds(Math.min(900, 30 * factor));
        }
        Duration remaining = Duration.between(now, job.expirationAt());
        if (remaining.isNegative() || remaining.isZero()) return Duration.ofSeconds(1);
        return requested.compareTo(remaining) > 0 ? remaining : requested;
    }
}
