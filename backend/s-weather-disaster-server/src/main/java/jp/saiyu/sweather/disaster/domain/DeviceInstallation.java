package jp.saiyu.sweather.disaster.domain;

import java.time.Instant;
import java.util.UUID;

public record DeviceInstallation(
        UUID deviceId,
        UUID generation,
        long installationRevision,
        String environment,
        String bundleId,
        byte[] encryptedToken,
        byte[] tokenHash,
        long tokenVersion,
        Instant tokenRegisteredAt,
        String appVersion,
        String registrationPurpose,
        InstallationState state,
        UUID activationId,
        String productPolicyVersion,
        Instant preparedAt,
        Instant preparedExpiresAt,
        Long snapshotBoundarySequence,
        Instant cleanupExpiresAt,
        String lastExpiredActivationFingerprint,
        Instant lastPrepareExpiredAt) {}
