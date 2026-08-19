package jp.saiyu.sweather.disaster.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record DisasterEvent(
        UUID eventId,
        int revision,
        long eventSequence,
        Instant publishedAt,
        String semanticEventId,
        String sourceVersionKey,
        String productPolicyVersion,
        DisasterKind kind,
        NotificationPurpose notificationPurpose,
        Instant issuedAt,
        Instant observedAt,
        String status,
        String severity,
        String title,
        String bodySummary,
        String sourceUrl,
        List<String> prefectureCodes) {}
