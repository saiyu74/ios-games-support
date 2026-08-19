package jp.saiyu.sweather.disaster.persistence;

import jp.saiyu.sweather.disaster.domain.DisasterEvent;
import jp.saiyu.sweather.disaster.domain.DisasterKind;
import jp.saiyu.sweather.disaster.domain.NotificationPurpose;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class EventRepository {
    private static final String EVENT_SELECT = """
            SELECT e.event_id,e.revision,e.event_sequence,e.published_at,e.semantic_event_id,
              e.source_version_key,e.product_policy_version,e.kind,e.notification_purpose,e.issued_at,
              e.observed_at,e.status,e.severity,e.title,e.body_summary,e.source_url,
              COALESCE(array_agg(DISTINCT r.prefecture_code) FILTER (WHERE r.prefecture_code IS NOT NULL),ARRAY[]::text[]) AS prefectures
            FROM disaster_event e LEFT JOIN affected_region r ON r.event_id=e.event_id AND r.revision=e.revision
            """;
    private final JdbcClient jdbc;

    public EventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<DisasterEvent> find(UUID eventId, Integer revision) {
        String where = revision == null
                ? " WHERE e.event_id=:id AND e.revision=(SELECT max(revision) FROM disaster_event WHERE event_id=:id) "
                : " WHERE e.event_id=:id AND e.revision=:revision ";
        var statement = jdbc.sql(EVENT_SELECT + where + " GROUP BY e.event_id,e.revision")
                .param("id", eventId);
        if (revision != null) statement.param("revision", revision);
        return statement.query(this::map).optional();
    }

    public List<DisasterEvent> matchingCandidates(List<String> prefectures, java.util.Set<DisasterKind> kinds,
                                                   long maxSequence) {
        return jdbc.sql(EVENT_SELECT + """
                WHERE e.event_sequence<=:maxSequence AND e.kind=ANY(string_to_array(:kinds,','))
                  AND EXISTS (SELECT 1 FROM affected_region x WHERE x.event_id=e.event_id AND x.revision=e.revision
                              AND x.prefecture_code=ANY(string_to_array(:prefectures,',')))
                GROUP BY e.event_id,e.revision ORDER BY e.event_sequence
                """).param("maxSequence", maxSequence)
                .param("kinds", kinds.stream().map(Enum::name).sorted().collect(java.util.stream.Collectors.joining(",")))
                .param("prefectures", String.join(",", prefectures)).query(this::map).list();
    }

    public List<DisasterEvent> page(List<String> prefectures, java.util.Set<DisasterKind> kinds,
                                    long afterSequence, int limitPlusOne) {
        return jdbc.sql(EVENT_SELECT + """
                WHERE e.event_sequence>:afterSequence AND e.kind=ANY(string_to_array(:kinds,','))
                  AND EXISTS (SELECT 1 FROM affected_region x WHERE x.event_id=e.event_id AND x.revision=e.revision
                              AND x.prefecture_code=ANY(string_to_array(:prefectures,',')))
                GROUP BY e.event_id,e.revision ORDER BY e.event_sequence LIMIT :limit
                """).param("afterSequence", afterSequence).param("limit", limitPlusOne)
                .param("kinds", kinds.stream().map(Enum::name).sorted().collect(java.util.stream.Collectors.joining(",")))
                .param("prefectures", String.join(",", prefectures)).query(this::map).list();
    }

    public long currentWatermark() {
        return jdbc.sql("SELECT last_committed_event_sequence FROM event_publish_watermark WHERE singleton_id=1")
                .query(Long.class).single();
    }

    public Optional<Instant> oldestPublishedAt() {
        return jdbc.sql("SELECT min(published_at) FROM disaster_event")
                .query((rs, row) -> rs.getTimestamp(1) == null ? null : rs.getTimestamp(1).toInstant()).optional();
    }

    public long oldestSequenceOrCurrent() {
        return jdbc.sql("""
                SELECT COALESCE((SELECT min(event_sequence) FROM disaster_event),
                                (SELECT last_committed_event_sequence+1 FROM event_publish_watermark WHERE singleton_id=1))
                """).query(Long.class).single();
    }

    private DisasterEvent map(ResultSet rs, int row) throws SQLException {
        var observed = rs.getTimestamp("observed_at");
        return new DisasterEvent(rs.getObject("event_id", UUID.class), rs.getInt("revision"),
                rs.getLong("event_sequence"), rs.getTimestamp("published_at").toInstant(),
                rs.getString("semantic_event_id"), rs.getString("source_version_key"),
                rs.getString("product_policy_version"), DisasterKind.valueOf(rs.getString("kind")),
                NotificationPurpose.valueOf(rs.getString("notification_purpose")),
                rs.getTimestamp("issued_at").toInstant(), observed == null ? null : observed.toInstant(),
                rs.getString("status"), rs.getString("severity"), rs.getString("title"),
                rs.getString("body_summary"), rs.getString("source_url"),
                Arrays.asList((String[]) rs.getArray("prefectures").getArray()));
    }
}
