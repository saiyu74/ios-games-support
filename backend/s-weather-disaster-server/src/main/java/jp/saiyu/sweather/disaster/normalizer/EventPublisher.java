package jp.saiyu.sweather.disaster.normalizer;

import jp.saiyu.sweather.disaster.domain.DisasterEvent;
import jp.saiyu.sweather.disaster.persistence.DbTime;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public final class EventPublisher {
    private final JdbcClient jdbc;
    private final EventMatcher matcher;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public EventPublisher(JdbcClient jdbc, EventMatcher matcher, TransactionTemplate transactions, Clock clock) {
        this.jdbc = jdbc; this.matcher = matcher; this.transactions = transactions; this.clock = clock;
    }

    public DisasterEvent publish(NormalizedEvent value) {
        requireValid(value);
        return transactions.execute(status -> {
            long watermark = jdbc.sql("""
                    SELECT last_committed_event_sequence FROM event_publish_watermark WHERE singleton_id=1 FOR UPDATE
                    """).query(Long.class).single();
            Optional<Existing> duplicate = jdbc.sql("""
                    SELECT event_id,revision,content_hash FROM disaster_event
                    WHERE semantic_event_id=:semantic AND source_version_key=:source
                    """).param("semantic", value.semanticEventId()).param("source", value.sourceVersionKey())
                    .query((rs, row) -> new Existing(rs.getObject(1, UUID.class), rs.getInt(2), rs.getBytes(3))).optional();
            if (duplicate.isPresent()) {
                if (!Arrays.equals(duplicate.get().contentHash(), value.contentHash()))
                    throw new EventContentInvariantViolation();
                return load(duplicate.get().eventId(), duplicate.get().revision());
            }
            ExistingIdentity identity = jdbc.sql("""
                    SELECT event_id,max(revision) revision FROM disaster_event WHERE semantic_event_id=:semantic
                    GROUP BY event_id ORDER BY max(revision) DESC LIMIT 1
                    """).param("semantic", value.semanticEventId())
                    .query((rs, row) -> new ExistingIdentity(rs.getObject(1, UUID.class), rs.getInt(2))).optional()
                    .orElse(new ExistingIdentity(UUID.randomUUID(), 0));
            int revision = identity.revision() + 1;
            long sequence = watermark + 1;
            Instant now = clock.instant();
            jdbc.sql("""
                    INSERT INTO disaster_event(event_id,revision,event_sequence,published_at,semantic_event_id,
                      source_version_key,product_policy_version,kind,notification_purpose,issued_at,observed_at,
                      status,severity,title,body_summary,source_url,content_hash)
                    VALUES(:id,:revision,:sequence,:published,:semantic,:source,:policy,:kind,:purpose,:issued,
                      :observed,:state,:severity,:title,:body,:url,:hash)
                    """).param("id", identity.eventId()).param("revision", revision).param("sequence", sequence)
                    .param("published", DbTime.utc(now)).param("semantic", value.semanticEventId())
                    .param("source", value.sourceVersionKey()).param("policy", value.productPolicyVersion())
                    .param("kind", value.kind().name()).param("purpose", value.notificationPurpose().name())
                    .param("issued", DbTime.utc(value.issuedAt()))
                    .param("observed", value.observedAt() == null ? null : DbTime.utc(value.observedAt()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                    .param("state", value.status()).param("severity", value.severity()).param("title", value.title())
                    .param("body", value.bodySummary()).param("url", value.sourceUrl()).param("hash", value.contentHash()).update();
            for (var region : value.regions()) jdbc.sql("""
                    INSERT INTO affected_region(event_id,revision,source_area_code,prefecture_code,area_code,
                      intensity,warning_level,region_master_version)
                    VALUES(:id,:revision,:source,:prefecture,:area,:intensity,:warning,:master)
                    """).param("id", identity.eventId()).param("revision", revision)
                    .param("source", region.sourceAreaCode()).param("prefecture", region.prefectureCode())
                    .param("area", region.areaCode(), java.sql.Types.VARCHAR)
                    .param("intensity", region.intensity(), java.sql.Types.VARCHAR)
                    .param("warning", region.warningLevel(), java.sql.Types.VARCHAR)
                    .param("master", region.regionMasterVersion()).update();
            jdbc.sql("""
                    UPDATE event_publish_watermark SET last_committed_event_sequence=:sequence,updated_at=:now
                    WHERE singleton_id=1
                    """).param("sequence", sequence).param("now", DbTime.utc(now)).update();
            DisasterEvent event = load(identity.eventId(), revision);
            matcher.match(event, now);
            return event;
        });
    }

    private DisasterEvent load(UUID eventId, int revision) {
        return matcher.eventRepository().find(eventId, revision).orElseThrow();
    }

    private void requireValid(NormalizedEvent value) {
        if (value.regions() == null || value.regions().isEmpty() || value.contentHash() == null
                || value.contentHash().length != 32 || value.title().length() > 60 || value.bodySummary().length() > 180)
            throw new IllegalArgumentException("Normalized event violates publication contract");
    }

    private record Existing(UUID eventId, int revision, byte[] contentHash) {}
    private record ExistingIdentity(UUID eventId, int revision) {}
}
