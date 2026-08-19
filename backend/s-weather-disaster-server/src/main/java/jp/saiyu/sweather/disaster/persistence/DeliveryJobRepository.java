package jp.saiyu.sweather.disaster.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class DeliveryJobRepository {
    private final JdbcClient jdbc;

    public DeliveryJobRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    public Optional<Claim> claim(String worker, Instant now, Duration lease) {
        UUID token = UUID.randomUUID();
        return jdbc.sql("""
                WITH candidate AS (
                  SELECT job_id FROM delivery_job
                  WHERE state='queued' AND next_attempt_at<=:now AND expiration_at>:now AND attempt_count<5
                  ORDER BY created_at FOR UPDATE SKIP LOCKED LIMIT 1
                )
                UPDATE delivery_job j SET state='leased',claim_token=:token,claimed_by=:worker,
                  leased_until=:lease,attempt_count=attempt_count+1,updated_at=:now
                FROM candidate c WHERE j.job_id=c.job_id
                RETURNING j.job_id,j.claim_token,j.event_id,j.revision,j.device_id,j.installation_generation,
                  j.subscription_revision,j.payload::text,j.expiration_at
                """).param("now", DbTime.utc(now)).param("token", token).param("worker", worker)
                .param("lease", DbTime.utc(now.plus(lease))).query(this::mapClaim).optional();
    }

    public Optional<Dispatch> beginDispatch(Claim claim, Instant now) {
        Optional<Dispatch> result = jdbc.sql("""
                    UPDATE delivery_job j SET state='dispatching',transport_state='prepared',
                      dispatch_started_at=:now,apns_id=COALESCE(j.apns_id,:apns),updated_at=:now
                    FROM device_installation i, disaster_subscription s
                    WHERE j.job_id=:job AND j.claim_token=:claim AND j.state='leased' AND j.leased_until>:now
                      AND i.device_id=j.device_id AND i.state='active'
                      AND i.generation=j.installation_generation
                      AND i.token_version=j.token_version
                      AND s.device_id=i.device_id AND s.subscription_revision=j.subscription_revision
                    RETURNING j.job_id,j.claim_token,j.payload::text,j.expiration_at,j.apns_id,
                      i.device_id,i.environment,i.bundle_id,i.encrypted_token,i.token_version,j.attempt_count,
                      j.collapse_id
                    """).param("now", DbTime.utc(now)).param("apns", UUID.randomUUID()).param("job", claim.jobId())
                    .param("claim", claim.claimToken()).query(this::mapDispatch).optional();
        if (result.isEmpty()) cancel(claim.jobId(), claim.claimToken(), now);
        return result;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void deferClaimedBeforeTransport(Claim claim, String reason) {
        int changed = jdbc.sql("""
                UPDATE delivery_job SET state='queued',transport_state=NULL,
                  attempt_count=GREATEST(attempt_count-1,0),apns_status=NULL,apns_reason=:reason,
                  apns_response_id=NULL,claim_token=NULL,claimed_by=NULL,leased_until=NULL
                WHERE job_id=:job AND claim_token=:claim AND state='leased'
                """).param("reason", reason).param("job", claim.jobId())
                .param("claim", claim.claimToken()).update();
        if (changed != 1) {
            throw new IllegalStateException("Claimed APNs delivery was not deferred exactly once");
        }
    }

    public boolean commitStreamStart(Dispatch dispatch, Instant now) {
        return jdbc.sql("""
                UPDATE delivery_job SET transport_state='streamStartCommitted',updated_at=:now
                WHERE job_id=:job AND claim_token=:claim AND state='dispatching' AND transport_state='prepared'
                """).param("now", DbTime.utc(now)).param("job", dispatch.jobId()).param("claim", dispatch.claimToken()).update() == 1;
    }

    @Transactional
    public DeliveryAttempt startAttempt(Dispatch job, UUID requestApnsId, long providerTokenGeneration, Instant now,
                                        Duration lease) {
        if (!job.apnsId().equals(requestApnsId)) {
            throw new IllegalArgumentException("APNs attempt request ID must match the delivery job");
        }
        if (lease == null || lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("APNs attempt lease must be positive");
        }
        int owned = jdbc.sql("""
                UPDATE delivery_job SET leased_until=:leasedUntil,updated_at=:now
                WHERE job_id=:job AND claim_token=:claim AND state='dispatching'
                  AND transport_state='streamStartCommitted'
                """).param("job", job.jobId()).param("claim", job.claimToken())
                .param("leasedUntil", DbTime.utc(now.plus(lease))).param("now", DbTime.utc(now)).update();
        if (owned != 1) throw new IllegalStateException("Delivery job is not owned for APNs attempt");
        int sequence = jdbc.sql("""
                SELECT COALESCE(max(attempt_sequence),0)+1 FROM delivery_attempt WHERE job_id=:job
                """).param("job", job.jobId()).query(Integer.class).single();
        UUID attemptId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO delivery_attempt(attempt_id,job_id,attempt_sequence,request_apns_id,
                  provider_token_generation,started_at,outcome)
                VALUES(:attempt,:job,:sequence,:apnsId,:generation,:now,'started')
                """).param("attempt", attemptId).param("job", job.jobId()).param("sequence", sequence)
                .param("apnsId", requestApnsId).param("generation", providerTokenGeneration)
                .param("now", DbTime.utc(now)).update();
        return new DeliveryAttempt(attemptId, sequence);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void lockForFinalization(Dispatch job, DeliveryAttempt attempt) {
        var query = jdbc.sql("""
                SELECT j.job_id FROM delivery_job j
                WHERE j.job_id=:job AND j.claim_token=:claim
                  AND j.state IN ('dispatching','deliveryOutcomeUnknown')
                  AND j.transport_state='streamStartCommitted'
                  AND (CAST(:attempt AS uuid) IS NULL OR EXISTS (
                    SELECT 1 FROM delivery_attempt a WHERE a.attempt_id=:attempt AND a.job_id=j.job_id
                      AND a.outcome='started' AND NOT EXISTS (
                        SELECT 1 FROM delivery_attempt later WHERE later.job_id=a.job_id
                          AND later.attempt_sequence>a.attempt_sequence)))
                FOR UPDATE
                """).param("job", job.jobId()).param("claim", job.claimToken())
                .param("attempt", attempt == null ? null : attempt.attemptId(), java.sql.Types.OTHER);
        if (query.query(UUID.class).optional().isEmpty()) {
            throw new IllegalStateException("Delivery job is not owned for APNs finalization");
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordRejectedAttemptAndContinue(Dispatch job, DeliveryAttempt attempt, int status, String reason,
                                                  UUID responseApnsId, Instant now, Duration lease) {
        if (lease == null || lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("APNs continuation lease must be positive");
        }
        lockForFinalization(job, attempt);
        completeAttemptResponse(attempt, status, reason, responseApnsId, now);
        int changed = jdbc.sql("""
                UPDATE delivery_job SET state='dispatching',leased_until=:leasedUntil,updated_at=:now
                WHERE job_id=:job AND claim_token=:claim
                  AND state IN ('dispatching','deliveryOutcomeUnknown')
                  AND transport_state='streamStartCommitted'
                """).param("leasedUntil", DbTime.utc(now.plus(lease))).param("now", DbTime.utc(now))
                .param("job", job.jobId()).param("claim", job.claimToken()).update();
        if (changed != 1) {
            throw new IllegalStateException("Delivery job continuation was not recorded exactly once");
        }
    }

    @Transactional
    public void completeAttemptResponse(DeliveryAttempt attempt, int status, String reason,
                                        UUID responseApnsId, Instant now) {
        completeAttemptResponse(attempt, status, reason, responseApnsId, null, null, now);
    }

    @Transactional
    public void completeAttemptResponse(DeliveryAttempt attempt, int status, String reason,
                                        UUID responseApnsId, Long timestampMillis, Long retryAfterSeconds,
                                        Instant now) {
        int changed = jdbc.sql("""
                UPDATE delivery_attempt SET outcome='responseReceived',finished_at=:now,http_status=:status,
                  apns_reason=:reason,response_apns_id=:responseApnsId,
                  response_timestamp_millis=:timestampMillis,retry_after_seconds=:retryAfterSeconds
                WHERE attempt_id=:attempt AND outcome='started'
                """).param("now", DbTime.utc(now)).param("status", status)
                .param("reason", reason, java.sql.Types.VARCHAR)
                .param("responseApnsId", responseApnsId, java.sql.Types.OTHER)
                .param("timestampMillis", timestampMillis, java.sql.Types.BIGINT)
                .param("retryAfterSeconds", retryAfterSeconds, java.sql.Types.BIGINT)
                .param("attempt", attempt.attemptId()).update();
        if (changed != 1) throw new IllegalStateException("APNs attempt response was not recorded exactly once");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void pauseKnownResponse(Dispatch job, DeliveryAttempt attempt, int status, String reason,
                                   UUID responseApnsId, Long timestampMillis, Long retryAfterSeconds, Instant now) {
        lockForFinalization(job, attempt);
        if (attempt != null) {
            completeAttemptResponse(attempt, status, reason, responseApnsId, timestampMillis, retryAfterSeconds, now);
        }
        int changed = jdbc.sql("""
                UPDATE delivery_job SET transport_state='responseReceivedClockPaused',apns_status=:status,
                  apns_reason=:reason,apns_response_id=:responseApnsId,
                  paused_response_timestamp_millis=:timestampMillis,
                  paused_retry_after_seconds=:retryAfterSeconds,updated_at=:now
                WHERE job_id=:job AND claim_token=:claim
                  AND state IN ('dispatching','deliveryOutcomeUnknown')
                  AND transport_state='streamStartCommitted'
                """).param("status", status).param("reason", reason, java.sql.Types.VARCHAR)
                .param("responseApnsId", responseApnsId, java.sql.Types.OTHER).param("now", DbTime.utc(now))
                .param("timestampMillis", timestampMillis, java.sql.Types.BIGINT)
                .param("retryAfterSeconds", retryAfterSeconds, java.sql.Types.BIGINT)
                .param("job", job.jobId()).param("claim", job.claimToken()).update();
        if (changed != 1) throw new IllegalStateException("Clock-paused APNs response was not recorded exactly once");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<PausedResponse> lockNextClockPausedResponse() {
        return jdbc.sql("""
                SELECT j.job_id,j.claim_token,j.payload::text,j.expiration_at,j.apns_id,
                  i.device_id,i.environment,i.bundle_id,i.encrypted_token,i.token_version,j.attempt_count,
                  j.collapse_id,j.apns_status,j.apns_reason,j.paused_response_timestamp_millis,
                  j.paused_retry_after_seconds,j.apns_response_id
                FROM delivery_job j
                JOIN device_installation i ON i.device_id=j.device_id
                WHERE j.state IN ('dispatching','deliveryOutcomeUnknown')
                  AND j.transport_state='responseReceivedClockPaused'
                ORDER BY j.updated_at,j.job_id
                FOR UPDATE OF j SKIP LOCKED LIMIT 1
                """).query((rs, row) -> new PausedResponse(mapDispatch(rs, row),
                        rs.getInt("apns_status"), rs.getString("apns_reason"),
                        rs.getObject("paused_response_timestamp_millis", Long.class),
                        rs.getObject("paused_retry_after_seconds", Long.class),
                        rs.getObject("apns_response_id", UUID.class))).optional();
    }

    @Transactional
    public void completeAttemptTransportUnknown(DeliveryAttempt attempt, String errorType, Instant now) {
        String normalized = errorType == null ? "UnknownTransportError"
                : errorType.substring(0, Math.min(128, errorType.length()));
        int changed = jdbc.sql("""
                UPDATE delivery_attempt SET outcome='transportUnknown',finished_at=:now,transport_error=:error
                WHERE attempt_id=:attempt AND outcome='started'
                """).param("now", DbTime.utc(now)).param("error", normalized)
                .param("attempt", attempt.attemptId()).update();
        if (changed != 1) throw new IllegalStateException("APNs attempt transport result was not recorded exactly once");
    }

    public void accepted(Dispatch job, int status, String reason, UUID responseApnsId, Instant now) {
        terminal(job, "accepted", status, reason, responseApnsId, now, true);
    }

    public void failed(Dispatch job, int status, String reason, UUID responseApnsId, Instant now) {
        terminal(job, "failed", status, reason, responseApnsId, now, true);
    }

    public void localFailure(Dispatch job, String reason, Instant now) {
        terminal(job, "failed", null, reason, null, now, true);
    }

    public void deferLocalFailure(Dispatch job, String reason) {
        int changed = jdbc.sql("""
                UPDATE delivery_job SET state='queued',transport_state=NULL,attempt_count=GREATEST(attempt_count-1,0),
                  apns_status=NULL,apns_reason=:reason,apns_response_id=NULL,
                  claim_token=NULL,claimed_by=NULL,leased_until=NULL
                WHERE job_id=:job AND claim_token=:claim
                  AND state='dispatching' AND transport_state='prepared'
                """).param("reason", reason).param("job", job.jobId())
                .param("claim", job.claimToken()).update();
        if (changed != 1) throw new IllegalStateException("Local APNs delivery deferral was not recorded exactly once");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void deferBeforeTransport(Dispatch job, DeliveryAttempt attempt, String reason) {
        int removed = jdbc.sql("""
                DELETE FROM delivery_attempt
                WHERE attempt_id=:attempt AND job_id=:job AND outcome='started'
                  AND NOT EXISTS (SELECT 1 FROM delivery_attempt later
                    WHERE later.job_id=:job AND later.attempt_sequence>:sequence)
                """).param("attempt", attempt.attemptId()).param("job", job.jobId())
                .param("sequence", attempt.attemptSequence()).update();
        if (removed != 1) throw new IllegalStateException("Unsent APNs attempt was not removed exactly once");
        int changed = jdbc.sql("""
                UPDATE delivery_job SET state='queued',transport_state=NULL,attempt_count=GREATEST(attempt_count-1,0),
                  apns_status=NULL,apns_reason=:reason,apns_response_id=NULL,
                  claim_token=NULL,claimed_by=NULL,leased_until=NULL
                WHERE job_id=:job AND claim_token=:claim
                  AND state='dispatching' AND transport_state='streamStartCommitted'
                """).param("reason", reason).param("job", job.jobId())
                .param("claim", job.claimToken()).update();
        if (changed != 1) throw new IllegalStateException("Unsent APNs delivery was not deferred exactly once");
    }

    public void unknown(Dispatch job, String reason, Instant now) {
        terminal(job, "deliveryOutcomeUnknown", null, reason, null, now, false);
    }

    public void unknown(Dispatch job, int status, String reason, UUID responseApnsId, Instant now) {
        terminal(job, "deliveryOutcomeUnknown", status, reason, responseApnsId, now, false);
    }

    public void retry(Dispatch job, int status, String reason, UUID responseApnsId, Instant now, Duration delay) {
        int changed = jdbc.sql("""
                UPDATE delivery_job SET state='queued',transport_state='responseReceived',apns_status=:status,
                  apns_reason=:reason,apns_response_id=:responseApnsId,next_attempt_at=:next,
                  claim_token=NULL,claimed_by=NULL,leased_until=NULL,updated_at=:now
                WHERE job_id=:job AND claim_token=:claim
                  AND state IN ('dispatching','deliveryOutcomeUnknown')
                """).param("status", status).param("reason", reason, java.sql.Types.VARCHAR)
                .param("responseApnsId", responseApnsId, java.sql.Types.OTHER)
                .param("next", DbTime.utc(now.plus(delay))).param("now", DbTime.utc(now)).param("job", job.jobId())
                .param("claim", job.claimToken()).update();
        if (changed != 1) throw new IllegalStateException("Delivery job retry was not finalized exactly once");
    }

    public boolean disableInstallationIfTokenVersion(UUID deviceId, long tokenVersion,
                                                     Instant invalidatedAt, Instant now) {
        int changed = jdbc.sql("""
                UPDATE device_installation SET state='disabled',disabled_at=:now,updated_at=:now,
                  installation_revision=installation_revision+1
                WHERE device_id=:id AND token_version=:tokenVersion AND state<>'disabled'
                  AND (CAST(:invalidatedAt AS timestamptz) IS NULL OR token_registered_at<=:invalidatedAt)
                """).param("now", DbTime.utc(now)).param("id", deviceId)
                .param("tokenVersion", tokenVersion)
                .param("invalidatedAt", invalidatedAt == null ? null : DbTime.utc(invalidatedAt),
                        java.sql.Types.TIMESTAMP_WITH_TIMEZONE).update();
        if (changed == 0) return false;
        jdbc.sql("DELETE FROM disaster_subscription WHERE device_id=:id").param("id", deviceId).update();
        jdbc.sql("DELETE FROM prepared_delivery_candidate WHERE device_id=:id").param("id", deviceId).update();
        jdbc.sql("""
                UPDATE device_mutation_idempotency SET expires_at=:expires
                WHERE device_id=:id AND operation='register' AND expires_at='infinity'::timestamptz
                """).param("expires", DbTime.utc(now.plus(Duration.ofDays(35)))).param("id", deviceId).update();
        jdbc.sql("""
                UPDATE delivery_job SET state='cancelled',updated_at=:now WHERE device_id=:id
                  AND (state IN ('queued','leased') OR (state='dispatching' AND transport_state='prepared'))
                """).param("now", DbTime.utc(now)).param("id", deviceId).update();
        return true;
    }

    public int recover(Instant now) {
        int expired = jdbc.sql("""
                UPDATE delivery_job SET state='expired',updated_at=:now
                WHERE expiration_at<=:now AND state IN ('queued','leased')
                """).param("now", DbTime.utc(now)).update();
        int exhausted = jdbc.sql("""
                UPDATE delivery_job SET state='failed',apns_reason='maximum_attempts_exceeded',updated_at=:now
                WHERE state='queued' AND attempt_count>=5
                """).param("now", DbTime.utc(now)).update();
        int leases = jdbc.sql("""
                UPDATE delivery_job SET state='queued',claim_token=NULL,claimed_by=NULL,leased_until=NULL,updated_at=:now
                WHERE state='leased' AND leased_until<=:now AND expiration_at>:now
                """).param("now", DbTime.utc(now)).update();
        int prepared = jdbc.sql("""
                UPDATE delivery_job SET state='queued',transport_state=NULL,claim_token=NULL,claimed_by=NULL,
                  leased_until=NULL,updated_at=:now
                WHERE state='dispatching' AND transport_state='prepared' AND leased_until<=:now
                """).param("now", DbTime.utc(now)).update();
        int rejectedExpired = recoverExpiredProviderToken(now, "expired", false);
        int rejectedExhausted = recoverExpiredProviderToken(now, "failed", true);
        int rejectedRetry = jdbc.sql("""
                UPDATE delivery_job j SET state='queued',transport_state='responseReceived',
                  apns_status=a.http_status,apns_reason=a.apns_reason,apns_response_id=a.response_apns_id,
                  next_attempt_at=:now,claim_token=NULL,claimed_by=NULL,leased_until=NULL,updated_at=:now
                FROM delivery_attempt a
                WHERE j.state='dispatching' AND j.transport_state='streamStartCommitted'
                  AND j.leased_until<=:now AND j.expiration_at>:now AND j.attempt_count<5
                  AND a.job_id=j.job_id AND a.outcome='responseReceived' AND a.http_status=403
                  AND a.apns_reason='ExpiredProviderToken'
                  AND NOT EXISTS (SELECT 1 FROM delivery_attempt later
                    WHERE later.job_id=a.job_id AND later.attempt_sequence>a.attempt_sequence)
                """).param("now", DbTime.utc(now)).update();
        int unknown = jdbc.sql("""
                UPDATE delivery_job SET state='deliveryOutcomeUnknown',updated_at=:now
                WHERE state='dispatching' AND transport_state='streamStartCommitted' AND leased_until<=:now
                """).param("now", DbTime.utc(now)).update();
        return expired + exhausted + leases + prepared + rejectedExpired + rejectedExhausted + rejectedRetry + unknown;
    }

    private int recoverExpiredProviderToken(Instant now, String state, boolean exhausted) {
        String timeAndAttempts = exhausted
                ? "j.expiration_at>:now AND j.attempt_count>=5"
                : "j.expiration_at<=:now";
        String reason = exhausted ? "maximum_attempts_exceeded" : "ExpiredProviderToken";
        return jdbc.sql("""
                UPDATE delivery_job j SET state=:state,transport_state='responseReceived',
                  apns_status=a.http_status,apns_reason=:reason,apns_response_id=a.response_apns_id,
                  claim_token=NULL,claimed_by=NULL,leased_until=NULL,updated_at=:now
                FROM delivery_attempt a
                WHERE j.state='dispatching' AND j.transport_state='streamStartCommitted'
                  AND j.leased_until<=:now AND %s
                  AND a.job_id=j.job_id AND a.outcome='responseReceived' AND a.http_status=403
                  AND a.apns_reason='ExpiredProviderToken'
                  AND NOT EXISTS (SELECT 1 FROM delivery_attempt later
                    WHERE later.job_id=a.job_id AND later.attempt_sequence>a.attempt_sequence)
                """.formatted(timeAndAttempts)).param("state", state).param("reason", reason)
                .param("now", DbTime.utc(now)).update();
    }

    private void cancel(UUID job, UUID claim, Instant now) {
        jdbc.sql("UPDATE delivery_job SET state='cancelled',updated_at=:now WHERE job_id=:job AND claim_token=:claim")
                .param("now", DbTime.utc(now)).param("job", job).param("claim", claim).update();
    }

    private void terminal(Dispatch job, String state, Integer status, String reason, UUID responseApnsId, Instant now,
                          boolean requireUpdate) {
        var query = jdbc.sql("""
                UPDATE delivery_job SET state=:state,transport_state='responseReceived',apns_status=:status,
                  apns_reason=:reason,apns_response_id=:responseApnsId,updated_at=:now
                WHERE job_id=:job AND claim_token=:claim
                  AND state IN ('dispatching','deliveryOutcomeUnknown')
                """).param("state", state).param("reason", reason, java.sql.Types.VARCHAR).param("now", DbTime.utc(now))
                .param("responseApnsId", responseApnsId, java.sql.Types.OTHER)
                .param("job", job.jobId()).param("claim", job.claimToken());
        if (status == null) query.param("status", null, java.sql.Types.INTEGER); else query.param("status", status);
        int changed = query.update();
        if (requireUpdate && changed != 1) {
            throw new IllegalStateException("Delivery job was not finalized exactly once");
        }
    }

    private Claim mapClaim(ResultSet rs, int row) throws SQLException {
        return new Claim(rs.getObject("job_id", UUID.class), rs.getObject("claim_token", UUID.class),
                rs.getObject("event_id", UUID.class), rs.getInt("revision"), rs.getObject("device_id", UUID.class),
                rs.getObject("installation_generation", UUID.class), rs.getLong("subscription_revision"),
                rs.getString("payload"), rs.getTimestamp("expiration_at").toInstant());
    }

    private Dispatch mapDispatch(ResultSet rs, int row) throws SQLException {
        return new Dispatch(rs.getObject("job_id", UUID.class), rs.getObject("claim_token", UUID.class),
                rs.getString("payload"), rs.getTimestamp("expiration_at").toInstant(),
                rs.getObject("apns_id", UUID.class), rs.getObject("device_id", UUID.class),
                rs.getString("environment"), rs.getString("bundle_id"), rs.getBytes("encrypted_token"),
                rs.getLong("token_version"), rs.getInt("attempt_count"), rs.getString("collapse_id"));
    }

    public record Claim(UUID jobId, UUID claimToken, UUID eventId, int revision, UUID deviceId,
                        UUID generation, long subscriptionRevision, String payload, Instant expirationAt) {}
    public record Dispatch(UUID jobId, UUID claimToken, String payload, Instant expirationAt, UUID apnsId,
                           UUID deviceId, String environment, String bundleId, byte[] encryptedToken,
                           long tokenVersion, int attemptCount, String collapseId) {}
    public record DeliveryAttempt(UUID attemptId, int attemptSequence) {}
    public record PausedResponse(Dispatch dispatch, int status, String reason, Long timestampMillis,
                                 Long retryAfterSeconds, UUID responseApnsId) {}
}
