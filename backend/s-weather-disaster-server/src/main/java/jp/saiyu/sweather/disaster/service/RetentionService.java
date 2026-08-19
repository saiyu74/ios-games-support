package jp.saiyu.sweather.disaster.service;

import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import jp.saiyu.sweather.disaster.persistence.InstallationRepository;
import jp.saiyu.sweather.disaster.persistence.RawBulletinRepository;
import java.time.Instant;
import java.security.SecureRandom;
import jp.saiyu.sweather.disaster.persistence.DbTime;
import jp.saiyu.sweather.disaster.config.StartupReadiness;
import jp.saiyu.sweather.disaster.config.ClockIntegrityGuard;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public final class RetentionService {
    private final InstallationRepository installations;
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final ClockIntegrityGuard clockIntegrity;
    private final SecureRandom random;
    private final RawBulletinRepository bulletins;
    private final StartupReadiness startupReadiness;

    public RetentionService(InstallationRepository installations, JdbcClient jdbc,
                            TransactionTemplate transactions, ClockIntegrityGuard clockIntegrity, SecureRandom random,
                            RawBulletinRepository bulletins, StartupReadiness startupReadiness) {
        this.installations = installations; this.jdbc = jdbc; this.transactions = transactions;
        this.clockIntegrity = clockIntegrity;
        this.random = random;
        this.bulletins = bulletins;
        this.startupReadiness = startupReadiness;
    }

    @Scheduled(fixedDelayString = "${sweather.retention.cleanup-delay:10m}", initialDelayString = "${sweather.retention.initial-delay:10s}")
    public void cleanup() {
        if (!startupReadiness.isReady()) return;
        Instant now;
        try {
            now = clockIntegrity.checkedInstant();
        } catch (ClockIntegrityGuard.ClockIntegrityException invalidClock) {
            return;
        }
        java.util.List<java.util.UUID> prepared;
        do {
            prepared = installations.expiredPreparedIds(now, 100);
            for (var id : prepared) transactions.executeWithoutResult(status -> installations.lock(id).ifPresent(value -> {
                if (value.preparedExpiresAt() != null && !now.isBefore(value.preparedExpiresAt())) {
                    installations.expirePrepare(id, value.activationId(),
                            CryptoSupport.sha256Base64Url(value.activationId().toString()), now);
                }
            }));
        } while (prepared.size() == 100);
        java.util.List<java.util.UUID> cleanup;
        do {
            cleanup = installations.expiredCleanupIds(now, 100);
            for (var id : cleanup) transactions.executeWithoutResult(status -> installations.lock(id).ifPresent(value -> {
                if (value.cleanupExpiresAt() != null && !now.isBefore(value.cleanupExpiresAt())) {
                    byte[] nonce = new byte[32];
                    random.nextBytes(nonce);
                    installations.expireCleanup(id, CryptoSupport.sha256(nonce), now);
                }
            }));
        } while (cleanup.size() == 100);
        java.util.List<java.util.UUID> cleanupFinal;
        do {
            cleanupFinal = installations.expiredCleanupFinalIds(now, 100);
            for (var id : cleanupFinal) transactions.executeWithoutResult(status ->
                    installations.lock(id).ifPresent(value -> {
                        if (value.state() == jp.saiyu.sweather.disaster.domain.InstallationState.cleanupExpired
                                && value.cleanupExpiresAt() != null && !now.isBefore(value.cleanupExpiresAt())) {
                            installations.finalizeCleanup(id, now);
                        }
                    }));
        } while (cleanupFinal.size() == 100);
        transactions.executeWithoutResult(status -> {
            jdbc.sql("DELETE FROM device_mutation_idempotency WHERE expires_at<=:now").param("now", DbTime.utc(now)).update();
            jdbc.sql("DELETE FROM disaster_challenge WHERE expires_at<=:cutoff")
                    .param("cutoff", DbTime.utc(now.minus(java.time.Duration.ofDays(1)))).update();
        });
        int deleted;
        do {
            deleted = bulletins.deleteExpiredRegular(now.minus(java.time.Duration.ofDays(90)), 1000);
        } while (deleted == 1000);
        do {
            deleted = bulletins.deleteReviewedQuarantine(now.minus(java.time.Duration.ofDays(365)), 1000);
        } while (deleted == 1000);
    }
}
