package jp.saiyu.sweather.disaster.config;

import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Set;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import jp.saiyu.sweather.disaster.apns.ApnsJwtProvider;
import jp.saiyu.sweather.disaster.normalizer.JmaBulletinNormalizer;
import jp.saiyu.sweather.disaster.security.AppAttestVerifier;

/** Prevents an intentionally incomplete production integration from appearing healthy. */
@Component
public final class ProductionReadinessGate implements ApplicationRunner {
    static final int MAX_APNS_WORKERS = 64;
    static final Duration MIN_APNS_REQUEST_TIMEOUT = Duration.ofSeconds(1);
    static final Duration MAX_APNS_REQUEST_TIMEOUT = Duration.ofSeconds(60);
    static final int MAX_APNS_PRIVATE_KEY_BYTES = 16 * 1024;
    private static final Set<PosixFilePermission> ALLOWED_PRIVATE_KEY_PERMISSIONS = EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.GROUP_READ);
    private static final Set<PosixFilePermission> PRODUCTION_PRIVATE_KEY_PERMISSIONS = EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.GROUP_READ);
    private static final Set<PosixFilePermission> PRODUCTION_SECRET_DIRECTORY_PERMISSIONS = EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
            PosixFilePermission.GROUP_READ,
            PosixFilePermission.GROUP_EXECUTE);
    private final SWeatherProperties properties;
    private final ObjectProvider<AppAttestVerifier> appAttestVerifier;
    private final ObjectProvider<JmaBulletinNormalizer> bulletinNormalizer;
    private final ApnsJwtProvider apnsJwtProvider;

    public ProductionReadinessGate(SWeatherProperties properties,
                                   ObjectProvider<AppAttestVerifier> appAttestVerifier,
                                   ObjectProvider<JmaBulletinNormalizer> bulletinNormalizer,
                                   ApnsJwtProvider apnsJwtProvider) {
        this.properties = properties;
        this.appAttestVerifier = appAttestVerifier;
        this.bulletinNormalizer = bulletinNormalizer;
        this.apnsJwtProvider = apnsJwtProvider;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (properties.collector().enabled()
                && (properties.productPolicy().currentVersion() == null
                || properties.productPolicy().currentVersion().contains("placeholder"))) {
            throw new IllegalStateException(
                    "Collector requires a reviewed JMA Product Policy and region master; placeholder policy is forbidden");
        }
        if (properties.collector().enabled()) {
            JmaBulletinNormalizer normalizer = bulletinNormalizer.getIfAvailable();
            if (normalizer == null || !normalizer.isProductionReady()) {
                throw new IllegalStateException("Collector requires a reviewed JMA bulletin normalizer");
            }
        }
        if (properties.apns().enabled()) {
            validateApnsExecutionSettings();
            requireText(properties.apns().teamId(), "APNs Team ID");
            requireText(properties.apns().keyId(), "APNs Key ID");
            requireText(properties.apns().bundleId(), "APNs bundle ID");
            requireText(properties.apns().privateKeyPath(), "APNs private key path");
            Path privateKey = Path.of(properties.apns().privateKeyPath()).toAbsolutePath().normalize();
            if (!Files.isRegularFile(privateKey, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("APNs private key file does not exist");
            }
            if (!java.util.Set.of("development", "production").contains(properties.apns().environment())) {
                throw new IllegalStateException("APNs environment must be development or production");
            }
            if (!properties.security().expectedEnvironment().equals(properties.apns().environment())) {
                throw new IllegalStateException("APNs environment must match the verified installation environment");
            }
            if (!properties.security().expectedBundleId().equals(properties.apns().bundleId())) {
                throw new IllegalStateException("APNs bundle ID must match the verified installation bundle ID");
            }
            validatePrivateKeyPermissions(privateKey);
            byte[] privateKeyPem = readBoundedPrivateKey(privateKey);
            try {
                apnsJwtProvider.validatePrivateKey(privateKeyPem);
            } finally {
                java.util.Arrays.fill(privateKeyPem, (byte) 0);
            }
        }
        if ("production".equals(properties.security().expectedEnvironment())) {
            AppAttestVerifier verifier = appAttestVerifier.getIfAvailable();
            if (verifier == null || !verifier.isProductionReady()) {
                throw new IllegalStateException(
                        "Production startup is blocked until a reviewed Apple App Attest verifier is installed");
            }
        }
    }

    private void validateApnsExecutionSettings() {
        int workers = properties.apns().workerCount();
        if (workers < 1 || workers > MAX_APNS_WORKERS) {
            throw new IllegalStateException("APNs worker count must be between 1 and " + MAX_APNS_WORKERS);
        }
        Duration timeout = properties.apns().requestTimeout();
        if (timeout == null || timeout.compareTo(MIN_APNS_REQUEST_TIMEOUT) < 0
                || timeout.compareTo(MAX_APNS_REQUEST_TIMEOUT) > 0) {
            throw new IllegalStateException("APNs request timeout must be between "
                    + MIN_APNS_REQUEST_TIMEOUT + " and " + MAX_APNS_REQUEST_TIMEOUT);
        }
    }

    private void validatePrivateKeyPermissions(Path privateKey) {
        if (!Files.isReadable(privateKey)) {
            throw new IllegalStateException("APNs private key must be readable by the service user");
        }
        try {
            PosixFileAttributes attributes = Files.readAttributes(
                    privateKey, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            requireSafePosixPrivateKey(attributes.permissions(), attributes.owner().getName(),
                    attributes.group().getName(),
                    "production".equals(properties.security().expectedEnvironment()));
            validateSecretDirectory(privateKey.getParent());
        } catch (UnsupportedOperationException unsupported) {
            if ("production".equals(properties.security().expectedEnvironment())) {
                throw new IllegalStateException(
                        "Production APNs private key requires a POSIX file system for permission validation",
                        unsupported);
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("APNs private key permissions could not be read", e);
        }
    }

    private byte[] readBoundedPrivateKey(Path privateKey) {
        try {
            long declaredSize = Files.readAttributes(
                    privateKey, java.nio.file.attribute.BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS).size();
            if (declaredSize < 1 || declaredSize > MAX_APNS_PRIVATE_KEY_BYTES) {
                throw new IllegalStateException("APNs private key must be between 1 and "
                        + MAX_APNS_PRIVATE_KEY_BYTES + " bytes");
            }
            ByteBuffer buffer = ByteBuffer.allocate(MAX_APNS_PRIVATE_KEY_BYTES + 1);
            Set<OpenOption> options = Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            try (SeekableByteChannel channel = Files.newByteChannel(privateKey, options)) {
                while (buffer.hasRemaining() && channel.read(buffer) >= 0) {
                    // Continue until EOF or one byte beyond the accepted maximum.
                }
            }
            if (buffer.position() < 1 || buffer.position() > MAX_APNS_PRIVATE_KEY_BYTES) {
                throw new IllegalStateException("APNs private key must be between 1 and "
                        + MAX_APNS_PRIVATE_KEY_BYTES + " bytes");
            }
            return java.util.Arrays.copyOf(buffer.array(), buffer.position());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("APNs private key could not be read", e);
        }
    }

    private void validateSecretDirectory(Path directory) throws java.io.IOException {
        if (!"production".equals(properties.security().expectedEnvironment())) return;
        if (directory == null || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Production APNs secret directory must be a real directory");
        }
        PosixFileAttributes attributes = Files.readAttributes(
                directory, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        requireSafePosixSecretDirectory(attributes.permissions(), attributes.owner().getName(),
                attributes.group().getName());
    }

    static void requireSafePosixSecretDirectory(Set<PosixFilePermission> permissions, String owner, String group) {
        if (!PRODUCTION_SECRET_DIRECTORY_PERMISSIONS.equals(permissions)
                || !"root".equals(owner) || !"sweather".equals(group)) {
            throw new IllegalStateException(
                    "Production APNs secret directory must be root:sweather with permissions 0750");
        }
    }

    static void requireSafePosixPrivateKey(Set<PosixFilePermission> permissions, String owner, String group,
                                           boolean production) {
        if (!ALLOWED_PRIVATE_KEY_PERMISSIONS.containsAll(permissions)) {
            throw new IllegalStateException(
                    "APNs private key permissions must not grant execute, group-write, or other access");
        }
        if (production && (!PRODUCTION_PRIVATE_KEY_PERMISSIONS.equals(permissions)
                || !"root".equals(owner) || !"sweather".equals(group))) {
            throw new IllegalStateException(
                    "Production APNs private key must be root:sweather with permissions 0640");
        }
    }

    private void requireText(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " is required");
    }
}
