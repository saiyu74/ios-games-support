package jp.saiyu.sweather.disaster.persistence;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import jp.saiyu.sweather.disaster.domain.DeviceInstallation;
import jp.saiyu.sweather.disaster.domain.DisasterEvent;
import jp.saiyu.sweather.disaster.domain.DisasterSubscription;
import jp.saiyu.sweather.disaster.handoff.EventKeyFactory;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class HandoffRepository {
    private final JdbcClient jdbc;
    private final EventKeyFactory eventKeyFactory;
    private final ObjectMapper objectMapper;

    public HandoffRepository(JdbcClient jdbc, EventKeyFactory eventKeyFactory, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.eventKeyFactory = eventKeyFactory;
        this.objectMapper = objectMapper;
    }

    public void insertCandidates(UUID activationId, UUID deviceId, long boundary,
                                 List<DisasterEvent> events, Instant now) {
        for (DisasterEvent event : events) {
            String eventKey = eventKeyFactory.create(event.productPolicyVersion(), event.kind(),
                    event.sourceVersionKey(), event.notificationPurpose());
            jdbc.sql("""
                    INSERT INTO prepared_delivery_candidate(activation_id,device_id,event_id,revision,event_sequence,
                      product_policy_version,source_version_key,category,notification_purpose,event_key,
                      snapshot_boundary_sequence,candidate_created_at)
                    VALUES(:activation,:device,:eventId,:revision,:sequence,:policy,:sourceKey,:category,:purpose,
                      :eventKey,:boundary,:now) ON CONFLICT DO NOTHING
                    """).param("activation", activationId).param("device", deviceId)
                    .param("eventId", event.eventId()).param("revision", event.revision())
                    .param("sequence", event.eventSequence()).param("policy", event.productPolicyVersion())
                    .param("sourceKey", event.sourceVersionKey()).param("category", event.kind().name())
                    .param("purpose", event.notificationPurpose().name()).param("eventKey", eventKey)
                    .param("boundary", boundary).param("now", DbTime.utc(now)).update();
        }
    }

    public List<Candidate> candidates(UUID activationId) {
        return jdbc.sql("""
                SELECT c.event_id,c.revision,c.event_sequence,c.event_key,e.kind,e.notification_purpose,
                  e.issued_at,e.title,e.body_summary,e.severity
                FROM prepared_delivery_candidate c JOIN disaster_event e
                  ON e.event_id=c.event_id AND e.revision=c.revision
                WHERE c.activation_id=:activation ORDER BY c.event_sequence
                """).param("activation", activationId).query((rs, row) -> new Candidate(
                        rs.getObject("event_id", UUID.class), rs.getInt("revision"),
                        rs.getLong("event_sequence"), rs.getString("event_key"), rs.getString("kind"),
                        rs.getString("notification_purpose"), rs.getTimestamp("issued_at").toInstant(),
                        rs.getString("title"), rs.getString("body_summary"), rs.getString("severity"))).list();
    }

    public void createJobs(DeviceInstallation installation, DisasterSubscription subscription,
                           List<Candidate> candidates, Set<String> seenEventKeys, Instant now) {
        for (Candidate candidate : candidates) {
            if (seenEventKeys.contains(candidate.eventKey())) continue;
            String category = candidate.kind();
            var alert = new java.util.LinkedHashMap<String, Object>();
            alert.put("title", candidate.title()); alert.put("body", candidate.bodySummary());
            var aps = new java.util.LinkedHashMap<String, Object>();
            aps.put("alert", alert); aps.put("sound", "default"); aps.put("category", apsCategory(category));
            aps.put("thread-id", "sweather.disaster." + category);
            aps.put("interruption-level", interruptionLevel(candidate, subscription));
            var custom = new java.util.LinkedHashMap<String, Object>();
            custom.put("schemaVersion", 1); custom.put("eventID", candidate.eventId().toString());
            custom.put("revision", candidate.revision()); custom.put("category", category);
            custom.put("issuedAt", candidate.issuedAt().truncatedTo(ChronoUnit.SECONDS).toString());
            custom.put("source", "jma");
            var payload = new java.util.LinkedHashMap<String, Object>();
            payload.put("aps", aps); payload.put("sweather", custom);
            try {
                String json = objectMapper.writeValueAsString(payload);
                if (json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 4096) {
                    throw new IllegalStateException("APNs payload exceeds 4096 bytes");
                }
                byte[] hash = CryptoSupport.sha256(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                String collapseId = collapseId(candidate);
                int inserted = jdbc.sql("""
                    INSERT INTO delivery_job(job_id,event_id,revision,device_id,installation_generation,
                          token_version,subscription_revision,notification_purpose,collapse_id,payload,payload_hash,state,next_attempt_at,
                          expiration_at,created_at,updated_at)
                    VALUES(:job,:eventId,:revision,:device,:generation,:tokenVersion,:subscriptionRevision,:purpose,
                          :collapseId,CAST(:payload AS jsonb),:hash,'queued',:now,:expiration,:now,:now)
                        ON CONFLICT(event_id,revision,device_id,notification_purpose) DO NOTHING
                        """).param("job", UUID.randomUUID()).param("eventId", candidate.eventId())
                        .param("revision", candidate.revision()).param("device", installation.deviceId())
                        .param("generation", installation.generation()).param("tokenVersion", installation.tokenVersion())
                        .param("subscriptionRevision", subscription.subscriptionRevision())
                        .param("purpose", candidate.notificationPurpose()).param("collapseId", collapseId)
                        .param("payload", json).param("hash", hash)
                        .param("now", DbTime.utc(now)).param("expiration", DbTime.utc(now.plus(24, ChronoUnit.HOURS))).update();
                if (inserted == 0) {
                    byte[] existing = jdbc.sql("""
                            SELECT payload_hash FROM delivery_job WHERE event_id=:eventId AND revision=:revision
                              AND device_id=:device AND notification_purpose=:purpose
                            """).param("eventId", candidate.eventId()).param("revision", candidate.revision())
                            .param("device", installation.deviceId()).param("purpose", candidate.notificationPurpose())
                            .query(byte[].class).single();
                    if (!CryptoSupport.constantTimeEquals(existing, hash)) {
                        throw new IllegalStateException("APNs payload invariant violation");
                    }
                }
            } catch (JacksonException e) {
                throw new IllegalStateException("Could not serialize APNs payload", e);
            }
        }
    }

    public Candidate candidate(DisasterEvent event) {
        return new Candidate(event.eventId(), event.revision(), event.eventSequence(),
                eventKeyFactory.create(event.productPolicyVersion(), event.kind(), event.sourceVersionKey(),
                        event.notificationPurpose()), event.kind().name(), event.notificationPurpose().name(),
                event.issuedAt(), event.title(), event.bodySummary(), event.severity());
    }

    private String interruptionLevel(Candidate candidate, DisasterSubscription subscription) {
        if (!subscription.timeSensitiveAllowed()) return "active";
        if (!"earthquake".equals(candidate.kind())) return "active";
        return switch (candidate.severity()) {
            case "5弱", "5強", "6弱", "6強", "7" -> "time-sensitive";
            default -> "active";
        };
    }

    public void deleteCandidates(UUID activationId) {
        jdbc.sql("DELETE FROM prepared_delivery_candidate WHERE activation_id=:activation")
                .param("activation", activationId).update();
    }

    private String apsCategory(String category) {
        return switch (category) {
            case "earthquake" -> "SWEATHER_DISASTER_EARTHQUAKE";
            case "tsunami" -> "SWEATHER_DISASTER_TSUNAMI";
            case "typhoon" -> "SWEATHER_DISASTER_TYPHOON";
            case "weatherWarning" -> "SWEATHER_DISASTER_WEATHER_WARNING";
            default -> throw new IllegalArgumentException("Unknown category");
        };
    }

    private String collapseId(Candidate candidate) {
        String value = candidate.eventId() + "." + candidate.notificationPurpose();
        if (value.getBytes(java.nio.charset.StandardCharsets.US_ASCII).length > 64) {
            return CryptoSupport.sha256Base64Url(value);
        }
        return value;
    }

    public record Candidate(UUID eventId, int revision, long eventSequence, String eventKey, String kind,
                            String notificationPurpose, Instant issuedAt, String title, String bodySummary,
                            String severity) {}
}
