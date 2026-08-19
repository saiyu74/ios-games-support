package jp.saiyu.sweather.disaster.service;

import jp.saiyu.sweather.disaster.api.ApiException;
import jp.saiyu.sweather.disaster.api.RecoveryAction;
import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import jp.saiyu.sweather.disaster.crypto.SecretMaterial;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import jp.saiyu.sweather.disaster.persistence.DbTime;

@Service
public final class IdempotencyService {
    private static final String KEY_VERSION = "v1";
    private static final Duration RETENTION = Duration.ofDays(35);
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final TransactionTemplate mutationTransactions;
    private final ObjectMapper mapper;
    private final byte[] key;
    private final Clock clock;

    public IdempotencyService(JdbcClient jdbc, TransactionTemplate transactions, ObjectMapper mapper,
                              SecretMaterial secrets, Clock clock) {
        this.jdbc = jdbc; this.transactions = transactions; this.mapper = mapper;
        this.key = secrets.idempotencyKey(); this.clock = clock;
        this.mutationTransactions = new TransactionTemplate(transactions.getTransactionManager());
        this.mutationTransactions.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_NESTED);
    }

    public <T> T execute(String rawKey, String operation, UUID deviceId, UUID generation,
                         Object requestBody, int responseStatus, Class<T> responseType, Supplier<T> action) {
        return executeResult(rawKey, operation, deviceId, generation, requestBody, responseStatus,
                responseType, action).value();
    }

    public <T> Execution<T> executeResult(String rawKey, String operation, UUID deviceId, UUID generation,
                                          Object requestBody, int responseStatus, Class<T> responseType,
                                          Supplier<T> action) {
        byte[] keyHmac = CryptoSupport.hmacSha256(key, rawKey.getBytes(StandardCharsets.UTF_8));
        byte[] bodyHash = canonicalHash(requestBody);
        try {
            return mutationTransactions.execute(status -> {
            jdbc.sql("SELECT pg_advisory_xact_lock(:lock)")
                    .param("lock", ByteBuffer.wrap(keyHmac).getLong())
                    .query((rs, row) -> Boolean.TRUE).single();
            deleteExpired(keyHmac);
            var existing = jdbc.sql("""
                    SELECT operation,device_id,generation,canonical_body_hash,response_status,response_metadata::text
                    FROM device_mutation_idempotency WHERE key_version=:version AND key_hmac=:key
                    """).param("version", KEY_VERSION).param("key", keyHmac)
                    .query((rs, row) -> new Stored(rs.getString(1), rs.getObject(2, UUID.class),
                            rs.getObject(3, UUID.class), rs.getBytes(4), rs.getInt(5), rs.getString(6))).optional();
            if (existing.isPresent()) {
                Stored value = existing.get();
                if (!operation.equals(value.operation()) || !deviceId.equals(value.deviceId())
                        || !java.util.Objects.equals(generation, value.generation())
                        || !CryptoSupport.constantTimeEquals(bodyHash, value.bodyHash())) {
                    throw ApiException.of(HttpStatus.CONFLICT, "idempotency_conflict",
                            RecoveryAction.fetchInstallation, "Idempotency-Key was used for another request");
                }
                if (value.status() != responseStatus) {
                    try {
                        FailureMetadata failure = mapper.readValue(value.json(), FailureMetadata.class);
                        throw new ApiException(org.springframework.http.HttpStatus.valueOf(value.status()), failure.code(),
                                failure.message(), failure.retryable(), failure.recoveryAction(),
                                failure.retryAfterSeconds(), failure.details());
                    } catch (ApiException e) { throw e; }
                    catch (Exception e) { throw new IllegalStateException("Could not restore idempotent failure", e); }
                }
                if (responseType == Void.class) return new Execution<>(null, true);
                try { return new Execution<>(mapper.readValue(value.json(), responseType), true); }
                catch (Exception e) { throw new IllegalStateException("Could not restore idempotent response", e); }
            }
            T result = action.get();
            try {
                String json = responseType == Void.class ? "{}" : mapper.writeValueAsString(result);
                var query = jdbc.sql("""
                        INSERT INTO device_mutation_idempotency(key_hmac,key_version,operation,device_id,generation,
                          canonical_body_hash,response_status,response_metadata,completed_at,expires_at)
                        VALUES(:key,:version,:operation,:device,:generation,:bodyHash,:responseStatus,
                          CAST(:response AS jsonb),:now,
                          CASE WHEN :persistent THEN 'infinity'::timestamptz ELSE :expires END)
                        """).param("key", keyHmac).param("version", KEY_VERSION).param("operation", operation)
                        .param("device", deviceId).param("bodyHash", bodyHash).param("responseStatus", responseStatus)
                        .param("response", json).param("now", DbTime.utc(clock.instant()))
                        .param("expires", DbTime.utc(clock.instant().plus(RETENTION)))
                        .param("persistent", "register".equals(operation));
                if (generation == null) query.param("generation", null, java.sql.Types.OTHER);
                else query.param("generation", generation);
                query.update();
                return new Execution<>(result, false);
            } catch (RuntimeException e) { throw e; }
            catch (Exception e) { throw new IllegalStateException("Could not save idempotent response", e); }
            });
        } catch (ApiException failure) {
            storeFailure(keyHmac, bodyHash, operation, deviceId, generation, failure);
            throw failure;
        }
    }

    public void executeVoid(String rawKey, String operation, UUID deviceId, UUID generation,
                            Object body, int responseStatus, Runnable action) {
        execute(rawKey, operation, deviceId, generation, body, responseStatus, Void.class,
                () -> { action.run(); return null; });
    }

    public Execution<Void> executeVoidResult(String rawKey, String operation, UUID deviceId, UUID generation,
                                               Object body, int responseStatus, Runnable action) {
        return executeResult(rawKey, operation, deviceId, generation, body, responseStatus, Void.class,
                () -> { action.run(); return null; });
    }

    public boolean completedReplayMatches(String rawKey, String operation, UUID deviceId, UUID generation,
                                          Object requestBody) {
        Boolean result = transactions.execute(status -> completedReplayMatchesInTransaction(
                rawKey, operation, deviceId, generation, requestBody));
        return Boolean.TRUE.equals(result);
    }

    private boolean completedReplayMatchesInTransaction(String rawKey, String operation, UUID deviceId,
                                                        UUID generation, Object requestBody) {
        byte[] keyHmac = CryptoSupport.hmacSha256(key, rawKey.getBytes(StandardCharsets.UTF_8));
        byte[] bodyHash = canonicalHash(requestBody);
        jdbc.sql("SELECT pg_advisory_xact_lock(:lock)").param("lock", ByteBuffer.wrap(keyHmac).getLong())
                .query((rs, row) -> Boolean.TRUE).single();
        deleteExpired(keyHmac);
        var existing = jdbc.sql("""
                SELECT operation,device_id,generation,canonical_body_hash
                FROM device_mutation_idempotency WHERE key_version=:version AND key_hmac=:key
                """).param("version", KEY_VERSION).param("key", keyHmac)
                .query((rs, row) -> new ReplayIdentity(rs.getString(1), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), rs.getBytes(4))).optional();
        if (existing.isEmpty()) return false;
        ReplayIdentity value = existing.get();
        if (!operation.equals(value.operation()) || !deviceId.equals(value.deviceId())
                || !java.util.Objects.equals(generation, value.generation())
                || !CryptoSupport.constantTimeEquals(bodyHash, value.bodyHash())) {
            throw ApiException.of(HttpStatus.CONFLICT, "idempotency_conflict",
                    RecoveryAction.fetchInstallation, "Idempotency-Key was used for another request");
        }
        return true;
    }

    private byte[] canonicalHash(Object value) {
        try {
            Object tree = mapper.convertValue(value, Object.class);
            return CryptoSupport.sha256(mapper.writeValueAsBytes(canonicalValue(tree)));
        } catch (Exception e) { throw new IllegalArgumentException("Request body cannot be canonicalized", e); }
    }

    /* Request collections are semantic sets in this API. Normalize nested DTO/envelope maps as well as direct DTOs. */
    private Object canonicalValue(Object value) {
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> result = new TreeMap<>();
            source.forEach((key, item) -> result.put(String.valueOf(key), canonicalValue(item)));
            return result;
        }
        if (value instanceof Collection<?> source) {
            var result = source.stream().map(this::canonicalValue).distinct().collect(java.util.stream.Collectors.toList());
            result.sort(Comparator.comparing(this::canonicalJson));
            return result;
        }
        return value;
    }

    private String canonicalJson(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (Exception e) { throw new IllegalArgumentException("Canonical value cannot be serialized", e); }
    }

    private void storeFailure(byte[] keyHmac, byte[] bodyHash, String operation, UUID deviceId,
                              UUID generation, ApiException failure) {
        transactions.executeWithoutResult(status -> {
            jdbc.sql("SELECT pg_advisory_xact_lock(:lock)").param("lock", ByteBuffer.wrap(keyHmac).getLong())
                    .query((rs, row) -> Boolean.TRUE).single();
            deleteExpired(keyHmac);
            boolean exists = jdbc.sql("""
                    SELECT EXISTS(SELECT 1 FROM device_mutation_idempotency WHERE key_version=:version AND key_hmac=:key)
                    """).param("version", KEY_VERSION).param("key", keyHmac).query(Boolean.class).single();
            if (exists) return;
            try {
                var metadata = new FailureMetadata(failure.code(), failure.getMessage(), failure.retryable(),
                        failure.recoveryAction(), failure.retryAfterSeconds(), failure.details());
                var query = jdbc.sql("""
                        INSERT INTO device_mutation_idempotency(key_hmac,key_version,operation,device_id,generation,
                          canonical_body_hash,response_status,response_metadata,completed_at,expires_at)
                        VALUES(:key,:version,:operation,:device,:generation,:hash,:status,CAST(:metadata AS jsonb),:now,:expires)
                        """).param("key", keyHmac).param("version", KEY_VERSION).param("operation", operation)
                        .param("device", deviceId).param("hash", bodyHash).param("status", failure.status().value())
                        .param("metadata", mapper.writeValueAsString(metadata)).param("now", DbTime.utc(clock.instant()))
                        .param("expires", DbTime.utc(clock.instant().plus(RETENTION)));
                if (generation == null) query.param("generation", null, java.sql.Types.OTHER);
                else query.param("generation", generation);
                query.update();
            } catch (Exception e) { throw new IllegalStateException("Could not save idempotent failure", e); }
        });
    }

    private void deleteExpired(byte[] keyHmac) {
        jdbc.sql("""
                DELETE FROM device_mutation_idempotency
                WHERE key_version=:version AND key_hmac=:key AND expires_at<=:now
                """).param("version", KEY_VERSION).param("key", keyHmac)
                .param("now", DbTime.utc(clock.instant())).update();
    }

    private record Stored(String operation, UUID deviceId, UUID generation, byte[] bodyHash, int status, String json) {
        Stored { bodyHash = Arrays.copyOf(bodyHash, bodyHash.length); }
    }
    private record ReplayIdentity(String operation, UUID deviceId, UUID generation, byte[] bodyHash) {
        ReplayIdentity { bodyHash = Arrays.copyOf(bodyHash, bodyHash.length); }
    }
    private record FailureMetadata(String code, String message, boolean retryable,
                                   RecoveryAction recoveryAction, Integer retryAfterSeconds,
                                   java.util.Map<String, Object> details) {}
    public record Execution<T>(T value, boolean replayed) {}
}
