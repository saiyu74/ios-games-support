package jp.saiyu.sweather.disaster.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import jp.saiyu.sweather.disaster.domain.DisasterKind;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class DeviceApiModels {
    private DeviceApiModels() {}

    public record ChallengeRequest(
            @Pattern(regexp = "attestation|assertion|deleteReplay") String purpose,
            @Pattern(regexp = "development|production") String environment,
            UUID installationID,
            @NotNull UUID requestID) {}

    public record ChallengeResponse(UUID challengeID, String nonce, Instant expiresAt) {}

    public record RegistrationRequest(
            @NotNull UUID installationID,
            @Pattern(regexp = "[0-9a-fA-F]{64,200}") String apnsToken,
            @Pattern(regexp = "development|production") String environment,
            @NotBlank @Size(max = 64) String appVersion,
            @Pattern(regexp = "normal|cleanup") String registrationPurpose,
            @NotBlank @Size(max = 32768) String attestationObject) {}

    public record TokenUpdateRequest(
            @NotNull UUID generation,
            @Pattern(regexp = "[0-9a-fA-F]{64,200}") String apnsToken,
            @NotBlank @Size(max = 64) String appVersion) {}

    public record SubscriptionRequest(
            @NotNull UUID generation,
            @NotEmpty @Size(max = 47) List<@Pattern(regexp = "[0-9]{2}") String> prefectureCodes,
            @Pattern(regexp = "3|4|5弱|5強|6弱|6強|7") String minimumIntensity,
            @NotEmpty Set<@NotNull DisasterKind> enabledKinds,
            boolean timeSensitiveAllowed,
            @Size(max = 128) String productPolicyVersion) {}

    public record ActivateRequest(
            @NotNull UUID generation,
            @NotNull UUID activationID,
            @Min(1) long subscriptionRevision,
            @NotBlank @Size(max = 128) String productPolicyVersion,
            @Size(max = 500) Set<@Pattern(regexp = "v1\\.[A-Za-z0-9_-]{43}") String> seenEventKeys) {}

    public record DeleteRequest(@NotNull UUID generation) {}

    public record InstallationResponse(
            String state,
            UUID generation,
            long installationRevision,
            UUID activationID,
            String environment,
            Long subscriptionRevision,
            Set<DisasterKind> enabledKinds,
            String productPolicyVersion,
            Instant preparedAt,
            Instant preparedExpiresAt,
            Instant cleanupExpiresAt,
            String lastExpiredActivationFingerprint,
            Instant lastPrepareExpiredAt,
            String syncResetCursor) {}

    public record PrepareResponse(
            String state,
            UUID activationID,
            long installationRevision,
            long subscriptionRevision,
            Instant preparedAt,
            Instant preparedExpiresAt,
            long snapshotBoundarySequence,
            String productPolicyVersion) {}

    public record SubscriptionResponse(
            long subscriptionRevision,
            List<String> prefectureCodes,
            String minimumIntensity,
            Set<DisasterKind> enabledKinds,
            boolean timeSensitiveAllowed,
            long subscriptionEffectiveSequence,
            String syncResetCursor) {}

    public record ActivationResponse(
            String state,
            UUID activationID,
            long installationRevision,
            long subscriptionRevision,
            String productPolicyVersion,
            String syncResetCursor) {}

    public record EventSummary(
            UUID eventID,
            int revision,
            long eventSequence,
            DisasterKind category,
            String status,
            String severity,
            String title,
            String bodySummary,
            Instant issuedAt,
            List<String> prefectureCodes) {}

    public record EventPage(List<EventSummary> events, String nextCursor, boolean hasMore) {}

    public record StatusResponse(String status, Instant time) {}
}
