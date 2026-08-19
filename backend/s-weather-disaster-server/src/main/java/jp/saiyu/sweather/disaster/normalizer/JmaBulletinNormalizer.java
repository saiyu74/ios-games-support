package jp.saiyu.sweather.disaster.normalizer;

import jp.saiyu.sweather.disaster.collector.SafeXml;
import java.util.List;
import java.util.Set;
import jp.saiyu.sweather.disaster.domain.DisasterKind;

/** Reviewed Product Policy/region-master extension point. No permissive default implementation is provided. */
public interface JmaBulletinNormalizer {
    boolean isProductionReady();

    Result normalize(byte[] originalXml, SafeXml.BulletinMetadata metadata,
                     String sourceUrl, String productPolicyVersion);

    enum Disposition { accepted, shadowOnly, ignored, quarantined }

    record Result(Disposition disposition, List<NormalizedEvent> events, Set<DisasterKind> affectedCategories) {
        public Result {
            events = List.copyOf(events);
            affectedCategories = Set.copyOf(affectedCategories);
            if (disposition == Disposition.accepted && events.isEmpty()) {
                throw new IllegalArgumentException("Accepted bulletin must publish at least one event");
            }
            if (disposition != Disposition.accepted && !events.isEmpty()) {
                throw new IllegalArgumentException("Only accepted bulletins may publish events");
            }
            Set<DisasterKind> eventCategories = events.stream().map(NormalizedEvent::kind)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            if (disposition == Disposition.accepted && !affectedCategories.equals(eventCategories)) {
                throw new IllegalArgumentException("Accepted categories must match published events");
            }
            if (disposition == Disposition.quarantined && affectedCategories.isEmpty()) {
                throw new IllegalArgumentException("Quarantined bulletin must identify affected categories");
            }
        }
    }
}
