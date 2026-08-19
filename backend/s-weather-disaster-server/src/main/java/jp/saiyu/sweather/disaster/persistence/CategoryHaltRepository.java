package jp.saiyu.sweather.disaster.persistence;

import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import jp.saiyu.sweather.disaster.domain.DisasterKind;
import java.time.Instant;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import jp.saiyu.sweather.disaster.security.CategoryClearApprovalVerifier;

@Repository
public class CategoryHaltRepository {
    private final JdbcClient jdbc;

    public CategoryHaltRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    @Transactional
    public void halt(Set<DisasterKind> categories, String reason, String sourceEntryId, Instant now) {
        byte[] sourceHash = CryptoSupport.sha256(sourceEntryId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var ordered = categories.stream().sorted(java.util.Comparator.comparing(Enum::name)).toList();
        ordered.forEach(this::lockCategory);
        for (DisasterKind category : ordered) {
            jdbc.sql("""
                    INSERT INTO delivery_category_halt(category,reason,source_entry_hash,halted_at,cleared_at)
                    VALUES(:category,:reason,:source,:now,NULL)
                    ON CONFLICT(category) DO UPDATE SET reason=excluded.reason,
                      source_entry_hash=excluded.source_entry_hash,halted_at=excluded.halted_at,cleared_at=NULL
                    """).param("category", category.name()).param("reason", reason)
                    .param("source", sourceHash).param("now", DbTime.utc(now)).update();
            jdbc.sql("""
                    UPDATE delivery_job j SET state='cancelled',updated_at=:now
                    FROM disaster_event e
                    WHERE j.event_id=e.event_id AND j.revision=e.revision AND e.kind=:category
                      AND (j.state IN ('queued','leased') OR
                           (j.state='dispatching' AND j.transport_state='prepared'))
                    """).param("now", DbTime.utc(now)).param("category", category.name()).update();
        }
    }

    public void lockCategory(DisasterKind category) {
        long key = java.nio.ByteBuffer.wrap(CryptoSupport.sha256(
                ("delivery-category:" + category.name()).getBytes(java.nio.charset.StandardCharsets.UTF_8))).getLong();
        jdbc.sql("SELECT pg_advisory_xact_lock(:key)").param("key", key)
                .query((rs, row) -> Boolean.TRUE).single();
    }

    public boolean isHalted(DisasterKind category) {
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM delivery_category_halt
                  WHERE category=:category AND cleared_at IS NULL)
                """).param("category", category.name()).query(Boolean.class).single();
    }

    @Transactional
    public boolean reviewedClear(DisasterKind category, byte[] expectedSourceHash,
                                 CategoryClearApprovalVerifier.Approval operator,
                                 CategoryClearApprovalVerifier.Approval approver, Instant now) {
        if (expectedSourceHash == null || expectedSourceHash.length != 32 || operator == null || approver == null
                || CryptoSupport.constantTimeEquals(operator.keyFingerprint(), approver.keyFingerprint())) {
            throw new IllegalArgumentException("Distinct signed approvals for the active halt are required");
        }
        lockCategory(category);
        boolean cleared = jdbc.sql("""
                UPDATE delivery_category_halt SET cleared_at=:now
                WHERE category=:category AND source_entry_hash=:source AND cleared_at IS NULL
                """).param("now", DbTime.utc(now)).param("category", category.name())
                .param("source", expectedSourceHash).update() == 1;
        if (cleared) {
            jdbc.sql("""
                    INSERT INTO delivery_category_halt_audit(category,action,operator_hash,approver_hash,
                      operator_approval_hash,approver_approval_hash,occurred_at)
                    VALUES(:category,'reviewed_clear',:operator,:approver,:operatorApproval,:approverApproval,:now)
                    """).param("category", category.name())
                    .param("operator", operator.keyFingerprint()).param("approver", approver.keyFingerprint())
                    .param("operatorApproval", operator.tokenHash())
                    .param("approverApproval", approver.tokenHash())
                    .param("now", DbTime.utc(now)).update();
        }
        return cleared;
    }

    public java.util.Optional<byte[]> activeSourceHash(DisasterKind category) {
        return jdbc.sql("""
                SELECT source_entry_hash FROM delivery_category_halt
                WHERE category=:category AND cleared_at IS NULL
                """).param("category", category.name()).query(byte[].class).optional();
    }
}
