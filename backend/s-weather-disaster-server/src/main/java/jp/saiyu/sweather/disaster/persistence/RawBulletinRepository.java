package jp.saiyu.sweather.disaster.persistence;

import jp.saiyu.sweather.disaster.collector.SafeXml;
import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import java.util.zip.GZIPInputStream;
import java.io.ByteArrayInputStream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class RawBulletinRepository {
    private final JdbcClient jdbc;

    public RawBulletinRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    public boolean alreadyStored(String sourceEntryId, String sourceUpdated) {
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM raw_bulletin WHERE source_entry_id=:id
                  AND source_updated IS NOT DISTINCT FROM :updated)
                """).param("id", sourceEntryId).param("updated", sourceUpdated, java.sql.Types.VARCHAR)
                .query(Boolean.class).single();
    }

    @Transactional
    public boolean storeQuarantined(String entryId, String sourceUpdated, String sourceUrl, String feedId, int status,
                                 String contentType, String etag, String lastModified,
                                 byte[] original, SafeXml.BulletinMetadata metadata,
                                 String policyVersion, Instant now) {
        byte[] hash = CryptoSupport.sha256(original);
        long entryLock = java.nio.ByteBuffer.wrap(CryptoSupport.sha256(
                entryId.getBytes(java.nio.charset.StandardCharsets.UTF_8))).getLong();
        jdbc.sql("SELECT pg_advisory_xact_lock(:lock)").param("lock", entryLock)
                .query((rs, row) -> Boolean.TRUE).single();
        jdbc.sql("""
                INSERT INTO raw_bulletin(raw_bulletin_id,source_entry_id,source_updated,source_url,feed_id,fetched_at,last_audited_at,http_status,
                  content_type,etag,last_modified,compressed_original_bytes,original_size,content_sha256,
                  product_code,product_policy_version,parser_version,disposition)
                VALUES(:id,:entry,:updated,:url,:feed,:now,:now,:status,:contentType,:etag,:lastModified,:bytes,:size,:hash,
                  :productCode,:policy,'jma-stax-v1','quarantined')
                ON CONFLICT(source_entry_id,content_sha256) DO UPDATE SET source_updated=excluded.source_updated,
                  fetched_at=excluded.fetched_at,last_audited_at=excluded.last_audited_at,
                  etag=excluded.etag,last_modified=excluded.last_modified
                """).param("id", UUID.randomUUID()).param("entry", entryId).param("url", sourceUrl)
                .param("updated", sourceUpdated, java.sql.Types.VARCHAR)
                .param("feed", feedId).param("now", DbTime.utc(now)).param("status", status)
                .param("contentType", contentType, java.sql.Types.VARCHAR)
                .param("etag", etag, java.sql.Types.VARCHAR)
                .param("lastModified", lastModified, java.sql.Types.VARCHAR)
                .param("bytes", gzip(original)).param("size", original.length)
                .param("hash", hash)
                .param("productCode", metadata.controlTitle(), java.sql.Types.VARCHAR)
                .param("policy", policyVersion).update();
        return jdbc.sql("""
                SELECT count(DISTINCT encode(content_sha256,'hex'))>1
                FROM raw_bulletin WHERE source_entry_id=:entry
                """).param("entry", entryId).query(Boolean.class).single();
    }

    public byte[] verifiedOriginal(String entryId, byte[] expectedHash) {
        StoredOriginal stored = jdbc.sql("""
                SELECT compressed_original_bytes,original_size,content_sha256
                FROM raw_bulletin WHERE source_entry_id=:entry AND content_sha256=:hash
                """).param("entry", entryId).param("hash", expectedHash)
                .query((rs, row) -> new StoredOriginal(rs.getBytes(1), rs.getInt(2), rs.getBytes(3))).single();
        byte[] restored = gunzip(stored.compressed(), stored.originalSize());
        if (restored.length != stored.originalSize()
                || !CryptoSupport.constantTimeEquals(expectedHash, stored.contentHash())
                || !CryptoSupport.constantTimeEquals(expectedHash, CryptoSupport.sha256(restored))) {
            throw new IllegalStateException("Stored raw bulletin verification failed");
        }
        return restored;
    }

    public void quarantineEntry(String entryId) {
        jdbc.sql("UPDATE raw_bulletin SET disposition='quarantined' WHERE source_entry_id=:entry")
                .param("entry", entryId).update();
    }

    public List<AuditTarget> dueAudits(Instant now, Duration interval, int limit) {
        return jdbc.sql("""
                SELECT source_entry_id,source_updated,source_url,feed_id,etag,last_modified,content_sha256
                FROM (
                  SELECT DISTINCT ON (source_entry_id) source_entry_id,source_updated,source_url,feed_id,
                    etag,last_modified,content_sha256,last_audited_at
                  FROM raw_bulletin ORDER BY source_entry_id,last_audited_at DESC
                ) latest
                WHERE last_audited_at<=:cutoff ORDER BY last_audited_at,source_entry_id LIMIT :limit
                """).param("cutoff", DbTime.utc(now.minus(interval))).param("limit", limit)
                .query((rs, row) -> new AuditTarget(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getBytes(7))).list();
    }

    public void touchAudit(AuditTarget target, Instant now, String etag, String lastModified) {
        jdbc.sql("""
                UPDATE raw_bulletin SET last_audited_at=:now,
                  etag=COALESCE(:etag,etag),last_modified=COALESCE(:lastModified,last_modified)
                WHERE source_entry_id=:entry AND content_sha256=:hash
                """).param("now", DbTime.utc(now)).param("etag", etag, java.sql.Types.VARCHAR)
                .param("lastModified", lastModified, java.sql.Types.VARCHAR)
                .param("entry", target.sourceEntryId()).param("hash", target.contentHash()).update();
    }

    public void markDisposition(String entryId, byte[] original,
                                jp.saiyu.sweather.disaster.normalizer.JmaBulletinNormalizer.Disposition disposition) {
        int changed = jdbc.sql("""
                UPDATE raw_bulletin SET disposition=:disposition
                WHERE source_entry_id=:entry AND content_sha256=:hash
                  AND disposition IN ('quarantined',:disposition)
                """).param("disposition", disposition.name()).param("entry", entryId)
                .param("hash", CryptoSupport.sha256(original)).update();
        if (changed != 1) throw new IllegalStateException("Raw bulletin disposition transition failed");
    }

    public int deleteExpiredRegular(Instant cutoff, int limit) {
        return jdbc.sql("""
                DELETE FROM raw_bulletin WHERE raw_bulletin_id IN (
                  SELECT raw_bulletin_id FROM raw_bulletin
                  WHERE disposition IN ('accepted','shadowOnly','ignored') AND fetched_at<:cutoff
                  ORDER BY fetched_at LIMIT :limit
                )
                """).param("cutoff", DbTime.utc(cutoff)).param("limit", limit).update();
    }

    public int deleteReviewedQuarantine(Instant cutoff, int limit) {
        return jdbc.sql("""
                DELETE FROM raw_bulletin WHERE raw_bulletin_id IN (
                  SELECT raw_bulletin_id FROM raw_bulletin
                  WHERE disposition='quarantined' AND quarantine_reviewed_at IS NOT NULL
                    AND fetched_at<:cutoff
                  ORDER BY fetched_at LIMIT :limit
                )
                """).param("cutoff", DbTime.utc(cutoff)).param("limit", limit).update();
    }

    public void markQuarantineReviewed(String entryId, Instant reviewedAt) {
        jdbc.sql("""
                UPDATE raw_bulletin SET quarantine_reviewed_at=:reviewedAt
                WHERE source_entry_id=:entry AND disposition='quarantined'
                """).param("reviewedAt", DbTime.utc(reviewedAt)).param("entry", entryId).update();
    }

    private byte[] gzip(byte[] value) {
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(output)) { gzip.write(value); }
            return output.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[] gunzip(byte[] value, int expectedSize) {
        if (expectedSize < 0) throw new IllegalStateException("Stored raw bulletin has an invalid size");
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(value))) {
            byte[] restored = gzip.readNBytes(expectedSize + 1);
            if (restored.length > expectedSize || gzip.read() != -1) {
                throw new IllegalStateException("Stored raw bulletin exceeds its recorded size");
            }
            return restored;
        } catch (IOException e) {
            throw new IllegalStateException("Stored raw bulletin cannot be decompressed", e);
        }
    }

    public record AuditTarget(String sourceEntryId, String sourceUpdated, String sourceUrl, String feedId,
                              String etag, String lastModified, byte[] contentHash) {}
    private record StoredOriginal(byte[] compressed, int originalSize, byte[] contentHash) {}
}
