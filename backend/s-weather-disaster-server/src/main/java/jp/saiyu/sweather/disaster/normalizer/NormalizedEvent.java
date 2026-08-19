package jp.saiyu.sweather.disaster.normalizer;

import jp.saiyu.sweather.disaster.domain.DisasterKind;
import jp.saiyu.sweather.disaster.domain.NotificationPurpose;
import java.time.Instant;
import java.util.List;

public record NormalizedEvent(String semanticEventId, String sourceVersionKey, String productPolicyVersion,
                              DisasterKind kind, NotificationPurpose notificationPurpose, Instant issuedAt,
                              Instant observedAt, String status, String severity, String title,
                              String bodySummary, String sourceUrl, byte[] contentHash, List<Region> regions) {
    public record Region(String sourceAreaCode, String prefectureCode, String areaCode,
                         String intensity, String warningLevel, String regionMasterVersion) {}
}
