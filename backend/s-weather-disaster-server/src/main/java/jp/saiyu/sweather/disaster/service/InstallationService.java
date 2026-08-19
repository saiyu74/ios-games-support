package jp.saiyu.sweather.disaster.service;

import jp.saiyu.sweather.disaster.api.ApiException;
import jp.saiyu.sweather.disaster.api.DeviceApiModels.*;
import jp.saiyu.sweather.disaster.api.RecoveryAction;
import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import jp.saiyu.sweather.disaster.crypto.TokenProtector;
import jp.saiyu.sweather.disaster.cursor.CursorCodec;
import jp.saiyu.sweather.disaster.domain.DeviceInstallation;
import jp.saiyu.sweather.disaster.domain.DisasterSubscription;
import jp.saiyu.sweather.disaster.domain.InstallationState;
import jp.saiyu.sweather.disaster.persistence.EventRepository;
import jp.saiyu.sweather.disaster.persistence.HandoffRepository;
import jp.saiyu.sweather.disaster.persistence.InstallationRepository;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public final class InstallationService {
    private static final Duration PREPARE_VALIDITY = Duration.ofHours(24);
    private final InstallationRepository installations;
    private final EventRepository events;
    private final HandoffRepository handoff;
    private final TokenProtector tokenProtector;
    private final CursorCodec cursors;
    private final SWeatherProperties properties;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public InstallationService(InstallationRepository installations, EventRepository events,
                               HandoffRepository handoff, TokenProtector tokenProtector,
                               CursorCodec cursors, SWeatherProperties properties,
                               TransactionTemplate transactions, Clock clock) {
        this.installations = installations;
        this.events = events;
        this.handoff = handoff;
        this.tokenProtector = tokenProtector;
        this.cursors = cursors;
        this.properties = properties;
        this.transactions = transactions;
        this.clock = clock;
    }

    public InstallationResponse register(RegistrationRequest request) {
        requireEnvironment(request.environment());
        Instant now = clock.instant();
        return transactions.execute(status -> {
            var protectedToken = tokenProtector.protect(request.installationID(), request.environment(),
                    properties.security().expectedBundleId(), request.apnsToken());
            installations.disableActiveByToken(request.environment(), properties.security().expectedBundleId(),
                    protectedToken.hash(), request.installationID(), now);
            InstallationState state = "cleanup".equals(request.registrationPurpose())
                    ? InstallationState.cleanupPendingDelete : InstallationState.inactive;
            Instant cleanup = state == InstallationState.cleanupPendingDelete ? now.plus(Duration.ofMinutes(10)) : null;
            DeviceInstallation value = new DeviceInstallation(request.installationID(), UUID.randomUUID(), 1,
                    request.environment(), properties.security().expectedBundleId(), protectedToken.encrypted(),
                    protectedToken.hash(), 1, now, request.appVersion(), request.registrationPurpose(), state,
                    null, null, null, null, null, cleanup, null, null);
            try {
                installations.insert(value, now);
            } catch (DuplicateKeyException e) {
                throw ApiException.of(HttpStatus.CONFLICT, "idempotency_conflict",
                        RecoveryAction.fetchInstallation, "Installation already exists");
            }
            return response(value, null);
        });
    }

    public InstallationResponse get(UUID deviceId) {
        cleanupExpiredPrepare(deviceId, clock.instant());
        DeviceInstallation installation = requireInstallation(deviceId);
        DisasterSubscription subscription = installations.findSubscription(deviceId).orElse(null);
        return response(installation, subscription);
    }

    public InstallationResponse updateToken(UUID deviceId, TokenUpdateRequest request, long expectedRevision) {
        Instant now = clock.instant();
        return transactions.execute(status -> {
            DeviceInstallation current = lockUsable(deviceId, request.generation());
            requireInstallationRevision(current, expectedRevision);
            var protectedToken = tokenProtector.protect(deviceId, current.environment(), current.bundleId(), request.apnsToken());
            installations.disableActiveByToken(current.environment(), current.bundleId(), protectedToken.hash(), deviceId, now);
            if (CryptoSupport.constantTimeEquals(current.tokenHash(), protectedToken.hash())) {
                installations.refreshSameToken(deviceId, protectedToken.encrypted(), request.appVersion(),
                        current.tokenVersion(), now);
            } else {
                installations.updateToken(deviceId, protectedToken.encrypted(), protectedToken.hash(), request.appVersion(), now);
            }
            return response(requireInstallation(deviceId), installations.findSubscription(deviceId).orElse(null));
        });
    }

    public PrepareResponse prepare(UUID deviceId, SubscriptionRequest request) {
        String policy = request.productPolicyVersion();
        if (policy == null || !properties.productPolicy().supportedVersions().contains(policy)) {
            throw new ApiException(HttpStatus.CONFLICT, "product_policy_unsupported",
                    "Product Policy is not supported", false, RecoveryAction.updateApp, null,
                    Map.of("currentProductPolicyVersion", properties.productPolicy().currentVersion(),
                            "minimumSupportedAppVersion", properties.productPolicy().minimumSupportedAppVersion()));
        }
        Instant now = clock.instant();
        cleanupExpiredPrepare(deviceId, now);
        return transactions.execute(status -> {
            long boundary = installations.lockWatermarkShared();
            DeviceInstallation current = lockUsable(deviceId, request.generation());
            if (current.state() != InstallationState.inactive) {
                throw stateConflict(current);
            }
            long subscriptionRevision = installations.findSubscription(deviceId)
                    .map(DisasterSubscription::subscriptionRevision).orElse(0L) + 1;
            UUID activationId = UUID.randomUUID();
            var subscription = subscription(deviceId, request, subscriptionRevision, boundary, boundary);
            installations.upsertSubscription(subscription, now);
            installations.markPrepared(deviceId, activationId, policy, now, now.plus(PREPARE_VALIDITY), boundary);
            List<jp.saiyu.sweather.disaster.domain.DisasterEvent> candidates =
                    events.matchingCandidates(subscription.prefectureCodes(), subscription.enabledKinds(), boundary)
                            .stream().filter(event -> matchesIntensity(event.severity(), subscription.minimumIntensity(),
                                    event.kind().name())).toList();
            handoff.insertCandidates(activationId, deviceId, boundary, candidates, now);
            DeviceInstallation updated = requireInstallation(deviceId);
            return new PrepareResponse("prepared", activationId, updated.installationRevision(),
                    subscriptionRevision, now, now.plus(PREPARE_VALIDITY), boundary, policy);
        });
    }

    public SubscriptionResponse updateSubscription(UUID deviceId, SubscriptionRequest request, long expectedRevision) {
        Instant now = clock.instant();
        return transactions.execute(status -> {
            long boundary = installations.lockWatermarkShared();
            DeviceInstallation installation = lockUsable(deviceId, request.generation());
            if (installation.state() != InstallationState.active) throw stateConflict(installation);
            DisasterSubscription current = installations.findSubscription(deviceId)
                    .orElseThrow(() -> stateConflict(installation));
            if (current.subscriptionRevision() != expectedRevision) {
                throw versionConflict(installation.installationRevision(), current.subscriptionRevision());
            }
            long newRevision = current.subscriptionRevision() + 1;
            DisasterSubscription updated = subscription(deviceId, request, newRevision, boundary, boundary);
            installations.upsertSubscription(updated, now);
            installations.cancelJobsForOlderSubscription(deviceId, newRevision, now);
            String cursor = cursors.issue(installation.environment(), deviceId, newRevision, boundary);
            return new SubscriptionResponse(newRevision, updated.prefectureCodes(), updated.minimumIntensity(),
                    updated.enabledKinds(), updated.timeSensitiveAllowed(), boundary, cursor);
        });
    }

    public ActivationResponse activate(UUID deviceId, ActivateRequest request) {
        Instant now = clock.instant();
        UUID expiredActivation = transactions.execute(status -> {
            DeviceInstallation candidate = installations.lock(deviceId).orElse(null);
            if (candidate == null || candidate.state() != InstallationState.prepared
                    || !request.generation().equals(candidate.generation())
                    || !request.activationID().equals(candidate.activationId())
                    || candidate.preparedExpiresAt() == null || now.isBefore(candidate.preparedExpiresAt())) {
                return null;
            }
            String fingerprint = CryptoSupport.sha256Base64Url(candidate.activationId().toString());
            installations.expirePrepare(deviceId, candidate.activationId(), fingerprint, now);
            return candidate.activationId();
        });
        if (expiredActivation != null) throw prepareExpired(expiredActivation);
        return transactions.execute(status -> {
            DeviceInstallation installation = lockUsable(deviceId, request.generation());
            DisasterSubscription subscription = installations.findSubscription(deviceId)
                    .orElseThrow(() -> stateConflict(installation));
            if (installation.state() == InstallationState.active
                    && request.activationID().equals(installation.activationId())) {
                String cursor = cursors.issue(installation.environment(), deviceId,
                        subscription.subscriptionRevision(), subscription.syncStartSequence());
                return new ActivationResponse("active", installation.activationId(),
                        installation.installationRevision(), subscription.subscriptionRevision(),
                        installation.productPolicyVersion(), cursor);
            }
            if (installation.state() != InstallationState.prepared
                    || !request.activationID().equals(installation.activationId())
                    || request.subscriptionRevision() != subscription.subscriptionRevision()) {
                throw stateConflict(installation);
            }
            if (!request.productPolicyVersion().equals(installation.productPolicyVersion())) {
                throw stateConflict(installation);
            }
            if (!now.isBefore(installation.preparedExpiresAt())) throw prepareExpired(installation.activationId());
            var candidates = handoff.candidates(request.activationID());
            Set<String> seen = request.seenEventKeys() == null ? Set.of() : request.seenEventKeys();
            handoff.createJobs(installation, subscription, candidates, seen, now);
            var minimumSequence = candidates.stream().mapToLong(HandoffRepository.Candidate::eventSequence).min();
            long syncStart = minimumSequence.isPresent() ? Math.max(0, minimumSequence.getAsLong() - 1)
                    : installation.snapshotBoundarySequence();
            installations.updateSyncStart(deviceId, syncStart, subscription.subscriptionEffectiveSequence(), now);
            handoff.deleteCandidates(request.activationID());
            installations.markActive(deviceId, now);
            DeviceInstallation updated = requireInstallation(deviceId);
            String cursor = cursors.issue(updated.environment(), deviceId, subscription.subscriptionRevision(), syncStart);
            return new ActivationResponse("active", updated.activationId(), updated.installationRevision(),
                    subscription.subscriptionRevision(), updated.productPolicyVersion(), cursor);
        });
    }

    public void delete(UUID deviceId, DeleteRequest request, long expectedRevision) {
        Instant now = clock.instant();
        transactions.executeWithoutResult(status -> {
            DeviceInstallation current = installations.lock(deviceId).orElse(null);
            if (current == null || current.state() == InstallationState.disabled) return;
            if (!current.generation().equals(request.generation())) throw stateConflict(current);
            requireInstallationRevision(current, expectedRevision);
            installations.disable(deviceId, now);
        });
    }

    private DisasterSubscription subscription(UUID deviceId, SubscriptionRequest request, long revision,
                                              long effective, long syncStart) {
        return new DisasterSubscription(deviceId, request.generation(),
                request.prefectureCodes().stream().distinct().sorted().toList(), request.minimumIntensity(),
                Set.copyOf(request.enabledKinds()), request.timeSensitiveAllowed(), revision, effective, syncStart);
    }

    private InstallationResponse response(DeviceInstallation value, DisasterSubscription subscription) {
        String cursor = value.state() == InstallationState.active && subscription != null
                ? cursors.issue(value.environment(), value.deviceId(), subscription.subscriptionRevision(),
                subscription.syncStartSequence()) : null;
        return new InstallationResponse(value.state().name(), value.generation(), value.installationRevision(),
                value.activationId(), value.environment(), subscription == null ? null : subscription.subscriptionRevision(),
                subscription == null ? null : subscription.enabledKinds(), value.productPolicyVersion(), value.preparedAt(),
                value.preparedExpiresAt(), value.cleanupExpiresAt(), value.lastExpiredActivationFingerprint(),
                value.lastPrepareExpiredAt(), cursor);
    }

    private DeviceInstallation requireInstallation(UUID deviceId) {
        return installations.find(deviceId).orElseThrow(() -> ApiException.of(HttpStatus.NOT_FOUND,
                "installation_not_found", RecoveryAction.none, "Installation was not found"));
    }

    private void cleanupExpiredPrepare(UUID deviceId, Instant now) {
        transactions.executeWithoutResult(status -> installations.lock(deviceId).ifPresent(value -> {
            if (value.state() == InstallationState.prepared && value.preparedExpiresAt() != null
                    && !now.isBefore(value.preparedExpiresAt())) {
                installations.expirePrepare(deviceId, value.activationId(),
                        CryptoSupport.sha256Base64Url(value.activationId().toString()), now);
            }
        }));
    }

    private DeviceInstallation lockUsable(UUID deviceId, UUID generation) {
        DeviceInstallation current = installations.lock(deviceId).orElseThrow(() -> ApiException.of(HttpStatus.NOT_FOUND,
                "installation_not_found", RecoveryAction.none, "Installation was not found"));
        if (current.state() == InstallationState.disabled || !current.generation().equals(generation)) {
            throw ApiException.of(HttpStatus.GONE, "installation_disabled",
                    RecoveryAction.disableLocalRegistration, "Installation is disabled");
        }
        if (current.state() == InstallationState.cleanupPendingDelete
                || current.state() == InstallationState.cleanupExpired) {
            throw ApiException.of(HttpStatus.FORBIDDEN, "cleanup_installation_restricted",
                    RecoveryAction.disableLocalRegistration, "Cleanup installation is restricted");
        }
        return current;
    }

    private void requireEnvironment(String environment) {
        if (!properties.security().expectedEnvironment().equals(environment)) {
            throw ApiException.of(HttpStatus.UNAUTHORIZED, "attestation_invalid", RecoveryAction.none,
                    "Environment does not match the server");
        }
    }

    private void requireInstallationRevision(DeviceInstallation installation, long expected) {
        if (installation.installationRevision() != expected) {
            throw versionConflict(installation.installationRevision(),
                    installations.findSubscription(installation.deviceId()).map(DisasterSubscription::subscriptionRevision).orElse(null));
        }
    }

    private ApiException versionConflict(long installationRevision, Long subscriptionRevision) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("currentInstallationRevision", installationRevision);
        if (subscriptionRevision != null) details.put("currentSubscriptionRevision", subscriptionRevision);
        return new ApiException(HttpStatus.CONFLICT, "resource_version_conflict", "Resource version conflicts",
                false, RecoveryAction.fetchInstallation, null, details);
    }

    private ApiException stateConflict(DeviceInstallation installation) {
        return new ApiException(HttpStatus.CONFLICT, "state_conflict", "Installation state conflicts",
                false, RecoveryAction.fetchInstallation, null,
                Map.of("currentInstallationRevision", installation.installationRevision()));
    }

    private ApiException prepareExpired(UUID activationId) {
        String fingerprint = CryptoSupport.sha256Base64Url(activationId.toString());
        return new ApiException(HttpStatus.GONE, "prepare_expired", "Prepared activation has expired",
                false, RecoveryAction.restartPrepare, null,
                Map.of("lastExpiredActivationFingerprint", fingerprint));
    }

    private boolean matchesIntensity(String eventSeverity, String minimum, String kind) {
        if (!"earthquake".equals(kind)) return true;
        List<String> order = List.of("3", "4", "5弱", "5強", "6弱", "6強", "7");
        int event = order.indexOf(eventSeverity);
        int threshold = order.indexOf(minimum);
        return event >= 0 && threshold >= 0 && event >= threshold;
    }
}
