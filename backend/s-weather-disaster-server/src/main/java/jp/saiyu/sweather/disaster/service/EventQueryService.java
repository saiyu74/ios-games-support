package jp.saiyu.sweather.disaster.service;

import jp.saiyu.sweather.disaster.api.ApiException;
import jp.saiyu.sweather.disaster.api.DeviceApiModels.EventPage;
import jp.saiyu.sweather.disaster.api.DeviceApiModels.EventSummary;
import jp.saiyu.sweather.disaster.api.RecoveryAction;
import jp.saiyu.sweather.disaster.cursor.CursorCodec;
import jp.saiyu.sweather.disaster.domain.DeviceInstallation;
import jp.saiyu.sweather.disaster.domain.DisasterEvent;
import jp.saiyu.sweather.disaster.domain.DisasterSubscription;
import jp.saiyu.sweather.disaster.domain.InstallationState;
import jp.saiyu.sweather.disaster.persistence.EventRepository;
import jp.saiyu.sweather.disaster.persistence.InstallationRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public final class EventQueryService {
    private final InstallationRepository installations;
    private final EventRepository events;
    private final CursorCodec cursors;
    private final Clock clock;

    public EventQueryService(InstallationRepository installations, EventRepository events,
                             CursorCodec cursors, Clock clock) {
        this.installations = installations;
        this.events = events;
        this.cursors = cursors;
        this.clock = clock;
    }

    public EventPage page(UUID deviceId, String cursorToken, int limit) {
        Context context = context(deviceId);
        CursorCodec.CursorPayload cursor = cursorToken == null || cursorToken.isBlank()
                ? cursors.verify(cursors.issue(context.installation.environment(), deviceId,
                        context.subscription.subscriptionRevision(), context.subscription.syncStartSequence()),
                context.installation.environment(), deviceId)
                : cursors.verify(cursorToken, context.installation.environment(), deviceId);
        if (cursor.subscriptionRevision() != context.subscription.subscriptionRevision()) {
            throw cursors.subscriptionChanged(cursors.issue(context.installation.environment(), deviceId,
                    context.subscription.subscriptionRevision(), context.subscription.syncStartSequence()),
                    context.subscription.subscriptionRevision());
        }
        if (cursors.expired(cursor)) {
            long oldestSequence = events.oldestSequenceOrCurrent();
            boolean truncated = cursor.scanThroughSequence() < oldestSequence - 1;
            long resetSequence = truncated ? Math.max(0, oldestSequence - 1) : cursor.scanThroughSequence();
            Instant oldest = events.oldestPublishedAt().orElse(clock.instant());
            throw cursors.expiredProblem(cursors.issue(context.installation.environment(), deviceId,
                    context.subscription.subscriptionRevision(), resetSequence),
                    context.subscription.subscriptionRevision(), truncated, oldest);
        }
        List<DisasterEvent> fetched = events.page(context.subscription.prefectureCodes(),
                context.subscription.enabledKinds(), cursor.scanThroughSequence(), limit + 1);
        boolean hasMore = fetched.size() > limit;
        List<DisasterEvent> page = hasMore ? fetched.subList(0, limit) : fetched;
        long scanThrough = hasMore ? page.getLast().eventSequence() : events.currentWatermark();
        String nextCursor = cursors.issue(context.installation.environment(), deviceId,
                context.subscription.subscriptionRevision(), scanThrough);
        return new EventPage(page.stream().map(this::summary).toList(), nextCursor, hasMore);
    }

    public EventSummary detail(UUID deviceId, UUID eventId, Integer revision) {
        Context context = context(deviceId);
        DisasterEvent event = events.find(eventId, revision).orElseThrow(() -> ApiException.of(
                HttpStatus.NOT_FOUND, "event_not_found", RecoveryAction.none, "Event was not found"));
        if (!context.subscription.enabledKinds().contains(event.kind())
                || event.prefectureCodes().stream().noneMatch(context.subscription.prefectureCodes()::contains)) {
            throw ApiException.of(HttpStatus.NOT_FOUND, "event_not_found", RecoveryAction.none,
                    "Event was not found");
        }
        return summary(event);
    }

    private Context context(UUID deviceId) {
        DeviceInstallation installation = installations.find(deviceId).orElseThrow(() -> ApiException.of(
                HttpStatus.NOT_FOUND, "installation_not_found", RecoveryAction.none, "Installation was not found"));
        if (installation.state() != InstallationState.active) {
            throw ApiException.of(HttpStatus.CONFLICT, "state_conflict", RecoveryAction.fetchInstallation,
                    "Installation is not active");
        }
        DisasterSubscription subscription = installations.findSubscription(deviceId).orElseThrow(() ->
                ApiException.of(HttpStatus.CONFLICT, "state_conflict", RecoveryAction.fetchInstallation,
                        "Subscription is missing"));
        return new Context(installation, subscription);
    }

    private EventSummary summary(DisasterEvent event) {
        return new EventSummary(event.eventId(), event.revision(), event.eventSequence(), event.kind(),
                event.status(), event.severity(), event.title(), event.bodySummary(), event.issuedAt(),
                event.prefectureCodes());
    }

    private record Context(DeviceInstallation installation, DisasterSubscription subscription) {}
}
