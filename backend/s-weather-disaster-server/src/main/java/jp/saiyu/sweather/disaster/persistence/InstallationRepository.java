package jp.saiyu.sweather.disaster.persistence;

import jp.saiyu.sweather.disaster.domain.DeviceInstallation;
import jp.saiyu.sweather.disaster.domain.DisasterKind;
import jp.saiyu.sweather.disaster.domain.DisasterSubscription;
import jp.saiyu.sweather.disaster.domain.InstallationState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class InstallationRepository {
    private static final String INSTALLATION_COLUMNS = """
            device_id, generation, installation_revision, environment, bundle_id,
            encrypted_token, token_hash, token_version, token_registered_at, app_version, registration_purpose, state,
            activation_id, prepared_product_policy_version, prepared_at, prepared_expires_at,
            snapshot_boundary_sequence, cleanup_expires_at, last_expired_activation_fingerprint,
            last_prepare_expired_at
            """;
    private final JdbcClient jdbc;

    public InstallationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<DeviceInstallation> find(UUID deviceId) {
        return jdbc.sql("SELECT " + INSTALLATION_COLUMNS + " FROM device_installation WHERE device_id=:id")
                .param("id", deviceId).query(this::mapInstallation).optional();
    }

    public Optional<DeviceInstallation> lock(UUID deviceId) {
        return jdbc.sql("SELECT " + INSTALLATION_COLUMNS
                        + " FROM device_installation WHERE device_id=:id FOR UPDATE")
                .param("id", deviceId).query(this::mapInstallation).optional();
    }

    public void insert(DeviceInstallation value, Instant now) {
        var statement = jdbc.sql("""
                INSERT INTO device_installation(
                  device_id,generation,installation_revision,environment,bundle_id,encrypted_token,token_hash,
                  token_version,token_registered_at,app_version,registration_purpose,state,cleanup_expires_at,last_seen_at,created_at,updated_at)
                VALUES(:id,:generation,:revision,:environment,:bundle,:token,:hash,:tokenVersion,:now,:appVersion,:purpose,:state,
                       :cleanup,:now,:now,:now)
                """).param("id", value.deviceId()).param("generation", value.generation())
                .param("revision", value.installationRevision()).param("environment", value.environment())
                .param("bundle", value.bundleId()).param("token", value.encryptedToken())
                .param("hash", value.tokenHash()).param("tokenVersion", value.tokenVersion()).param("appVersion", value.appVersion())
                .param("purpose", value.registrationPurpose()).param("state", value.state().name())
                .param("now", DbTime.utc(now));
        if (value.cleanupExpiresAt() == null) statement.param("cleanup", null, java.sql.Types.TIMESTAMP_WITH_TIMEZONE);
        else statement.param("cleanup", DbTime.utc(value.cleanupExpiresAt()));
        statement.update();
    }

    public List<UUID> disableActiveByToken(String environment, String bundleId, byte[] tokenHash,
                                           UUID excludingDeviceId, Instant now) {
        List<UUID> disabledIds = jdbc.sql("""
                SELECT device_id FROM device_installation
                WHERE environment=:environment AND bundle_id=:bundle AND token_hash=:hash
                  AND state IN ('inactive','prepared','active','cleanupPendingDelete')
                  AND (:excluding IS NULL OR device_id<>:excluding)
                ORDER BY device_id FOR UPDATE
                """).param("environment", environment)
                .param("bundle", bundleId).param("hash", tokenHash)
                .param("excluding", excludingDeviceId, java.sql.Types.OTHER).query(UUID.class).list();
        disabledIds.forEach(id -> disable(id, now));
        return disabledIds;
    }

    public long lockWatermarkShared() {
        return jdbc.sql("SELECT last_committed_event_sequence FROM event_publish_watermark WHERE singleton_id=1 FOR SHARE")
                .query(Long.class).single();
    }

    public Optional<DisasterSubscription> findSubscription(UUID deviceId) {
        return jdbc.sql("SELECT * FROM disaster_subscription WHERE device_id=:id")
                .param("id", deviceId).query(this::mapSubscription).optional();
    }

    public List<UUID> matchingDeviceIds(DisasterKind kind, List<String> prefectures) {
        return jdbc.sql("""
                SELECT i.device_id FROM device_installation i JOIN disaster_subscription s ON s.device_id=i.device_id
                WHERE i.state IN ('prepared','active') AND :kind=ANY(s.enabled_kinds)
                  AND s.prefecture_codes && string_to_array(:prefectures,',')
                ORDER BY i.device_id
                """).param("kind", kind.name()).param("prefectures", String.join(",", prefectures))
                .query(UUID.class).list();
    }

    public void upsertSubscription(DisasterSubscription subscription, Instant now) {
        String prefectures = String.join(",", subscription.prefectureCodes());
        String kinds = subscription.enabledKinds().stream().map(Enum::name).sorted().collect(Collectors.joining(","));
        jdbc.sql("""
                INSERT INTO disaster_subscription(device_id,generation,prefecture_codes,minimum_intensity,
                  enabled_kinds,time_sensitive_allowed,subscription_revision,subscription_effective_sequence,
                  sync_start_sequence,updated_at)
                VALUES(:id,:generation,string_to_array(:prefectures,','),:intensity,string_to_array(:kinds,','),
                  :timeSensitive,:revision,:effective,:syncStart,:now)
                ON CONFLICT(device_id) DO UPDATE SET generation=excluded.generation,
                  prefecture_codes=excluded.prefecture_codes,minimum_intensity=excluded.minimum_intensity,
                  enabled_kinds=excluded.enabled_kinds,time_sensitive_allowed=excluded.time_sensitive_allowed,
                  subscription_revision=excluded.subscription_revision,
                  subscription_effective_sequence=excluded.subscription_effective_sequence,
                  sync_start_sequence=excluded.sync_start_sequence,updated_at=excluded.updated_at
                """).param("id", subscription.deviceId()).param("generation", subscription.generation())
                .param("prefectures", prefectures).param("intensity", subscription.minimumIntensity())
                .param("kinds", kinds).param("timeSensitive", subscription.timeSensitiveAllowed())
                .param("revision", subscription.subscriptionRevision())
                .param("effective", subscription.subscriptionEffectiveSequence())
                .param("syncStart", subscription.syncStartSequence()).param("now", DbTime.utc(now)).update();
    }

    public void markPrepared(UUID deviceId, UUID activationId, String policyVersion,
                             Instant preparedAt, Instant expiresAt, long boundary) {
        jdbc.sql("""
                UPDATE device_installation SET state='prepared',activation_id=:activation,
                  prepared_product_policy_version=:policy,prepared_at=:preparedAt,prepared_expires_at=:expiresAt,
                  snapshot_boundary_sequence=:boundary,installation_revision=installation_revision+1,updated_at=:preparedAt
                WHERE device_id=:id
                """).param("activation", activationId).param("policy", policyVersion)
                .param("preparedAt", DbTime.utc(preparedAt)).param("expiresAt", DbTime.utc(expiresAt)).param("boundary", boundary)
                .param("id", deviceId).update();
    }

    public void markActive(UUID deviceId, Instant now) {
        jdbc.sql("""
                UPDATE device_installation SET state='active',installation_revision=installation_revision+1,
                  updated_at=:now WHERE device_id=:id
                """).param("now", DbTime.utc(now)).param("id", deviceId).update();
    }

    public void updateSyncStart(UUID deviceId, long syncStart, long effective, Instant now) {
        jdbc.sql("""
                UPDATE disaster_subscription SET sync_start_sequence=:syncStart,
                  subscription_effective_sequence=:effective,updated_at=:now WHERE device_id=:id
                """).param("syncStart", syncStart).param("effective", effective)
                .param("now", DbTime.utc(now)).param("id", deviceId).update();
    }

    public void cancelJobsForOlderSubscription(UUID deviceId, long currentRevision, Instant now) {
        jdbc.sql("""
                UPDATE delivery_job SET state='cancelled',updated_at=:now
                WHERE device_id=:id AND subscription_revision<:revision
                  AND (state IN ('queued','leased') OR (state='dispatching' AND transport_state='prepared'))
                """).param("now", DbTime.utc(now)).param("id", deviceId).param("revision", currentRevision).update();
    }

    public void updateToken(UUID deviceId, byte[] encrypted, byte[] hash, String appVersion, Instant now) {
        jdbc.sql("""
                UPDATE device_installation SET encrypted_token=:token,token_hash=:hash,token_version=token_version+1,
                  token_registered_at=:now,app_version=:appVersion,installation_revision=installation_revision+1,
                  last_seen_at=:now,updated_at=:now WHERE device_id=:id
                """).param("token", encrypted).param("hash", hash).param("appVersion", appVersion)
                .param("now", DbTime.utc(now)).param("id", deviceId).update();
    }

    public void refreshSameToken(UUID deviceId, byte[] encrypted, String appVersion, long currentTokenVersion, Instant now) {
        jdbc.sql("""
                UPDATE device_installation SET encrypted_token=:token,token_version=token_version+1,token_registered_at=:now,
                  app_version=:appVersion,installation_revision=installation_revision+1,
                  last_seen_at=:now,updated_at=:now WHERE device_id=:id AND token_version=:currentVersion
                """).param("token", encrypted).param("appVersion", appVersion)
                .param("now", DbTime.utc(now)).param("id", deviceId)
                .param("currentVersion", currentTokenVersion).update();
        jdbc.sql("""
                UPDATE delivery_job SET token_version=:newVersion,updated_at=:now
                WHERE device_id=:id AND token_version=:currentVersion
                  AND (state IN ('queued','leased') OR (state='dispatching' AND transport_state='prepared'))
                """).param("newVersion", currentTokenVersion + 1).param("currentVersion", currentTokenVersion)
                .param("now", DbTime.utc(now)).param("id", deviceId).update();
    }

    public void disable(UUID deviceId, Instant now) {
        jdbc.sql("""
                UPDATE device_installation SET state='disabled',disabled_at=:now,
                  installation_revision=installation_revision+1,updated_at=:now WHERE device_id=:id
                """).param("now", DbTime.utc(now)).param("id", deviceId).update();
        jdbc.sql("DELETE FROM disaster_subscription WHERE device_id=:id").param("id", deviceId).update();
        jdbc.sql("DELETE FROM prepared_delivery_candidate WHERE device_id=:id").param("id", deviceId).update();
        expireRegistrationIdempotency(deviceId, now);
        jdbc.sql("""
                UPDATE delivery_job SET state='cancelled',updated_at=:now
                WHERE device_id=:id AND (state IN ('queued','leased') OR (state='dispatching' AND transport_state='prepared'))
                """).param("now", DbTime.utc(now)).param("id", deviceId).update();
    }

    private void expireRegistrationIdempotency(UUID deviceId, Instant now) {
        jdbc.sql("""
                UPDATE device_mutation_idempotency SET expires_at=:expires
                WHERE device_id=:id AND operation='register' AND expires_at='infinity'::timestamptz
                """).param("expires", DbTime.utc(now.plus(java.time.Duration.ofDays(35))))
                .param("id", deviceId).update();
    }

    public void expirePrepare(UUID deviceId, UUID activationId, String fingerprint, Instant now) {
        jdbc.sql("DELETE FROM prepared_delivery_candidate WHERE activation_id=:activation")
                .param("activation", activationId).update();
        jdbc.sql("DELETE FROM disaster_subscription WHERE device_id=:id").param("id", deviceId).update();
        jdbc.sql("""
                UPDATE device_installation SET state='inactive',activation_id=NULL,prepared_product_policy_version=NULL,
                  prepared_at=NULL,prepared_expires_at=NULL,snapshot_boundary_sequence=NULL,
                  last_expired_activation_fingerprint=:fingerprint,last_prepare_expired_at=:now,
                  installation_revision=installation_revision+1,updated_at=:now WHERE device_id=:id
                """).param("fingerprint", fingerprint).param("now", DbTime.utc(now)).param("id", deviceId).update();
    }

    public List<UUID> expiredPreparedIds(Instant now, int limit) {
        return jdbc.sql("""
                SELECT device_id FROM device_installation
                WHERE state='prepared' AND prepared_expires_at<=:now ORDER BY prepared_expires_at LIMIT :limit
                """).param("now", DbTime.utc(now)).param("limit", limit).query(UUID.class).list();
    }

    public List<UUID> expiredCleanupIds(Instant now, int limit) {
        return jdbc.sql("""
                SELECT device_id FROM device_installation WHERE state='cleanupPendingDelete'
                  AND cleanup_expires_at<=:now ORDER BY cleanup_expires_at LIMIT :limit
                """).param("now", DbTime.utc(now)).param("limit", limit).query(UUID.class).list();
    }

    public List<UUID> expiredCleanupFinalIds(Instant now, int limit) {
        return jdbc.sql("""
                SELECT device_id FROM device_installation WHERE state='cleanupExpired'
                  AND cleanup_expires_at<=:now ORDER BY cleanup_expires_at LIMIT :limit
                """).param("now", DbTime.utc(now)).param("limit", limit).query(UUID.class).list();
    }

    public void expireCleanup(UUID deviceId, byte[] tombstoneHash, Instant now) {
        jdbc.sql("""
                UPDATE device_installation SET state='cleanupExpired',encrypted_token=:empty,
                  token_hash=:hash,disabled_at=:now,cleanup_expires_at=:finalExpiry,
                  updated_at=:now,installation_revision=installation_revision+1
                WHERE device_id=:id AND state='cleanupPendingDelete'
                """).param("empty", new byte[0]).param("hash", tombstoneHash)
                .param("finalExpiry", DbTime.utc(now.plus(java.time.Duration.ofDays(35))))
                .param("now", DbTime.utc(now)).param("id", deviceId).update();
        expireRegistrationIdempotency(deviceId, now);
    }

    public void finalizeCleanup(UUID deviceId, Instant now) {
        jdbc.sql("""
                UPDATE device_installation SET state='disabled',disabled_at=:now,
                  installation_revision=installation_revision+1,updated_at=:now
                WHERE device_id=:id AND state='cleanupExpired' AND cleanup_expires_at<=:now
                """).param("now", DbTime.utc(now)).param("id", deviceId).update();
    }

    private DeviceInstallation mapInstallation(ResultSet rs, int row) throws SQLException {
        return new DeviceInstallation(rs.getObject("device_id", UUID.class),
                rs.getObject("generation", UUID.class), rs.getLong("installation_revision"),
                rs.getString("environment"), rs.getString("bundle_id"), rs.getBytes("encrypted_token"),
                rs.getBytes("token_hash"), rs.getLong("token_version"), instant(rs, "token_registered_at"),
                rs.getString("app_version"), rs.getString("registration_purpose"),
                InstallationState.valueOf(rs.getString("state")), rs.getObject("activation_id", UUID.class),
                rs.getString("prepared_product_policy_version"), instant(rs, "prepared_at"),
                instant(rs, "prepared_expires_at"), rs.getObject("snapshot_boundary_sequence", Long.class),
                instant(rs, "cleanup_expires_at"), rs.getString("last_expired_activation_fingerprint"),
                instant(rs, "last_prepare_expired_at"));
    }

    private DisasterSubscription mapSubscription(ResultSet rs, int row) throws SQLException {
        var prefectures = Arrays.asList((String[]) rs.getArray("prefecture_codes").getArray());
        var kinds = Arrays.stream((String[]) rs.getArray("enabled_kinds").getArray())
                .map(DisasterKind::valueOf).collect(Collectors.toUnmodifiableSet());
        return new DisasterSubscription(rs.getObject("device_id", UUID.class),
                rs.getObject("generation", UUID.class), prefectures, rs.getString("minimum_intensity"),
                kinds, rs.getBoolean("time_sensitive_allowed"), rs.getLong("subscription_revision"),
                rs.getLong("subscription_effective_sequence"), rs.getLong("sync_start_sequence"));
    }

    private Instant instant(ResultSet rs, String column) throws SQLException {
        var value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
