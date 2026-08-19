package jp.saiyu.sweather.disaster.domain;

import java.util.List;
import java.util.Set;
import java.util.UUID;

public record DisasterSubscription(
        UUID deviceId,
        UUID generation,
        List<String> prefectureCodes,
        String minimumIntensity,
        Set<DisasterKind> enabledKinds,
        boolean timeSensitiveAllowed,
        long subscriptionRevision,
        long subscriptionEffectiveSequence,
        long syncStartSequence) {}
