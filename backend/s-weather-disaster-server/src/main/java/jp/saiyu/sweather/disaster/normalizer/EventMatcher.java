package jp.saiyu.sweather.disaster.normalizer;

import jp.saiyu.sweather.disaster.domain.DisasterEvent;
import jp.saiyu.sweather.disaster.domain.InstallationState;
import jp.saiyu.sweather.disaster.persistence.EventRepository;
import jp.saiyu.sweather.disaster.persistence.HandoffRepository;
import jp.saiyu.sweather.disaster.persistence.InstallationRepository;
import jp.saiyu.sweather.disaster.persistence.CategoryHaltRepository;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
public final class EventMatcher {
    private final InstallationRepository installations;
    private final HandoffRepository handoff;
    private final EventRepository events;
    private final CategoryHaltRepository categoryHalts;

    public EventMatcher(InstallationRepository installations, HandoffRepository handoff, EventRepository events,
                        CategoryHaltRepository categoryHalts) {
        this.installations = installations; this.handoff = handoff; this.events = events;
        this.categoryHalts = categoryHalts;
    }

    void match(DisasterEvent event, Instant now) {
        categoryHalts.lockCategory(event.kind());
        if (categoryHalts.isHalted(event.kind())) return;
        for (var deviceId : installations.matchingDeviceIds(event.kind(), event.prefectureCodes())) {
            var installation = installations.lock(deviceId).orElse(null);
            if (installation == null) continue;
            var subscription = installations.findSubscription(deviceId).orElse(null);
            if (subscription == null || !subscription.enabledKinds().contains(event.kind())
                    || event.prefectureCodes().stream().noneMatch(subscription.prefectureCodes()::contains)
                    || !event.productPolicyVersion().equals(installation.productPolicyVersion())
                    || !matchesIntensity(event.severity(), subscription.minimumIntensity(), event.kind().name())) continue;
            if (installation.state() == InstallationState.prepared && installation.preparedExpiresAt() != null
                    && now.isBefore(installation.preparedExpiresAt())
                    && event.productPolicyVersion().equals(installation.productPolicyVersion())) {
                handoff.insertCandidates(installation.activationId(), deviceId,
                        installation.snapshotBoundarySequence(), List.of(event), now);
            } else if (installation.state() == InstallationState.active) {
                handoff.createJobs(installation, subscription, List.of(handoff.candidate(event)), Set.of(), now);
            }
        }
    }

    EventRepository eventRepository() { return events; }

    private boolean matchesIntensity(String severity, String minimum, String kind) {
        if (!"earthquake".equals(kind)) return true;
        List<String> order = List.of("3", "4", "5弱", "5強", "6弱", "6強", "7");
        return order.indexOf(severity) >= order.indexOf(minimum) && order.indexOf(minimum) >= 0;
    }
}
