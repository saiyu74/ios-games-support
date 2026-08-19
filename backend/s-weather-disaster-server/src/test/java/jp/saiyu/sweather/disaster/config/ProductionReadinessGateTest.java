package jp.saiyu.sweather.disaster.config;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Clock;
import java.util.Base64;
import java.util.EnumSet;
import jp.saiyu.sweather.disaster.apns.ApnsJwtProvider;
import jp.saiyu.sweather.disaster.normalizer.JmaBulletinNormalizer;
import jp.saiyu.sweather.disaster.security.AppAttestVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.DefaultApplicationArguments;

class ProductionReadinessGateTest {
    @Test
    void invalidApnsWorkerCountAndRequestTimeoutFailStartup() throws Exception {
        var key = createEcPrivateKey("secp256r1");
        try {
            SWeatherProperties properties = mock(SWeatherProperties.class);
            when(properties.collector()).thenReturn(new SWeatherProperties.Collector(false, Duration.ofMinutes(1),
                    Duration.ofSeconds(5), Duration.ofSeconds(15), 1, 1, Duration.ofHours(6), 1));
            when(properties.security()).thenReturn(new SWeatherProperties.Security("", "", "", "",
                    "jp.saiyu.sweather", "development", ""));
            @SuppressWarnings("unchecked") ObjectProvider<AppAttestVerifier> attest = mock(ObjectProvider.class);
            @SuppressWarnings("unchecked") ObjectProvider<JmaBulletinNormalizer> normalizer = mock(ObjectProvider.class);
            var gate = gate(properties, attest, normalizer);

            assertInvalidApnsExecution(gate, properties, key, 0, Duration.ofSeconds(15), "worker count");
            assertInvalidApnsExecution(gate, properties, key, -1, Duration.ofSeconds(15), "worker count");
            assertInvalidApnsExecution(gate, properties, key, 65, Duration.ofSeconds(15), "worker count");
            assertInvalidApnsExecution(gate, properties, key, 1, null, "request timeout");
            assertInvalidApnsExecution(gate, properties, key, 1, Duration.ZERO, "request timeout");
            assertInvalidApnsExecution(gate, properties, key, 1, Duration.ofSeconds(-1), "request timeout");
            assertInvalidApnsExecution(gate, properties, key, 1, Duration.ofSeconds(61), "request timeout");
        } finally {
            Files.deleteIfExists(key);
        }
    }

    @Test
    void apnsExecutionBoundaryValuesPassStartupValidation() throws Exception {
        var key = createEcPrivateKey("secp256r1");
        try {
            SWeatherProperties properties = baseProperties("development");
            @SuppressWarnings("unchecked") ObjectProvider<AppAttestVerifier> attest = mock(ObjectProvider.class);
            @SuppressWarnings("unchecked") ObjectProvider<JmaBulletinNormalizer> normalizer = mock(ObjectProvider.class);
            var gate = gate(properties, attest, normalizer);

            when(properties.apns()).thenReturn(apns(key, 1, Duration.ofSeconds(1), "development",
                    "jp.saiyu.sweather"));
            assertThatCode(() -> gate.run(new DefaultApplicationArguments())).doesNotThrowAnyException();

            when(properties.apns()).thenReturn(apns(key, 64, Duration.ofSeconds(60), "development",
                    "jp.saiyu.sweather"));
            assertThatCode(() -> gate.run(new DefaultApplicationArguments())).doesNotThrowAnyException();
        } finally {
            Files.deleteIfExists(key);
        }
    }

    @Test
    void corruptOrNonP256PrivateKeyFailsStartup() throws Exception {
        Path corrupt = Files.createTempFile("apns-corrupt", ".p8");
        Path p384 = createEcPrivateKey("secp384r1");
        try {
            Files.writeString(corrupt, "not a private key", StandardCharsets.US_ASCII);
            SWeatherProperties properties = baseProperties("development");
            @SuppressWarnings("unchecked") ObjectProvider<AppAttestVerifier> attest = mock(ObjectProvider.class);
            @SuppressWarnings("unchecked") ObjectProvider<JmaBulletinNormalizer> normalizer = mock(ObjectProvider.class);

            when(properties.apns()).thenReturn(apns(corrupt, 1, Duration.ofSeconds(15), "development",
                    "jp.saiyu.sweather"));
            assertThatThrownBy(() -> gate(properties, attest, normalizer).run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("private key");

            when(properties.apns()).thenReturn(apns(p384, 1, Duration.ofSeconds(15), "development",
                    "jp.saiyu.sweather"));
            assertThatThrownBy(() -> gate(properties, attest, normalizer).run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("P-256");
        } finally {
            Files.deleteIfExists(corrupt);
            Files.deleteIfExists(p384);
        }
    }

    @Test
    void symlinkOrOverPermissivePrivateKeyFailsStartup() throws Exception {
        Path key = createEcPrivateKey("secp256r1");
        Path link = key.resolveSibling(key.getFileName() + ".link");
        try {
            SWeatherProperties properties = baseProperties("development");
            @SuppressWarnings("unchecked") ObjectProvider<AppAttestVerifier> attest = mock(ObjectProvider.class);
            @SuppressWarnings("unchecked") ObjectProvider<JmaBulletinNormalizer> normalizer = mock(ObjectProvider.class);

            Files.createSymbolicLink(link, key);
            when(properties.apns()).thenReturn(apns(link, 1, Duration.ofSeconds(15), "development",
                    "jp.saiyu.sweather"));
            assertThatThrownBy(() -> gate(properties, attest, normalizer).run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("does not exist");

            if (Files.getFileStore(key).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(key, EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.GROUP_READ,
                        PosixFilePermission.OTHERS_READ));
                when(properties.apns()).thenReturn(apns(key, 1, Duration.ofSeconds(15), "development",
                        "jp.saiyu.sweather"));
                assertThatThrownBy(() -> gate(properties, attest, normalizer)
                        .run(new DefaultApplicationArguments()))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("permissions");
            }
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(key);
        }
    }

    @Test
    void productionPosixContractAllowsRoot0640AndRejectsNonRootOwner() {
        var permissions0640 = EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ);

        assertThatCode(() -> ProductionReadinessGate.requireSafePosixPrivateKey(
                permissions0640, "root", "sweather", true)).doesNotThrowAnyException();
        assertThatThrownBy(() -> ProductionReadinessGate.requireSafePosixPrivateKey(
                permissions0640, "sweather", "sweather", true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("root:sweather");
        assertThatThrownBy(() -> ProductionReadinessGate.requireSafePosixPrivateKey(
                permissions0640, "root", "staff", true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("root:sweather");
    }

    @Test
    void productionSecretDirectoryContractRequiresRootSweather0750() {
        var permissions0750 = EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.GROUP_EXECUTE);

        assertThatCode(() -> ProductionReadinessGate.requireSafePosixSecretDirectory(
                permissions0750, "root", "sweather")).doesNotThrowAnyException();
        assertThatThrownBy(() -> ProductionReadinessGate.requireSafePosixSecretDirectory(
                permissions0750, "root", "staff"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("0750");

        var groupWritable = EnumSet.copyOf(permissions0750);
        groupWritable.add(PosixFilePermission.GROUP_WRITE);
        assertThatThrownBy(() -> ProductionReadinessGate.requireSafePosixSecretDirectory(
                groupWritable, "root", "sweather"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("0750");
    }

    @Test
    void validatedPrivateKeyBytesRemainUsableAfterPathContentChanges() throws Exception {
        Path key = createEcPrivateKey("secp256r1");
        try {
            SWeatherProperties properties = baseProperties("development");
            when(properties.apns()).thenReturn(apns(key, 1, Duration.ofSeconds(15), "development",
                    "jp.saiyu.sweather"));
            @SuppressWarnings("unchecked") ObjectProvider<AppAttestVerifier> attest = mock(ObjectProvider.class);
            @SuppressWarnings("unchecked") ObjectProvider<JmaBulletinNormalizer> normalizer = mock(ObjectProvider.class);
            ApnsJwtProvider jwt = new ApnsJwtProvider(properties, Clock.systemUTC());
            new ProductionReadinessGate(properties, attest, normalizer, jwt)
                    .run(new DefaultApplicationArguments());

            Files.writeString(key, "replaced after validation", StandardCharsets.US_ASCII);

            assertThatCode(jwt::token).doesNotThrowAnyException();
        } finally {
            Files.deleteIfExists(key);
        }
    }

    @Test
    void tokenCreationRejectsConfiguredPathUntilStartupValidationCachesTheKey() throws Exception {
        Path key = createEcPrivateKey("secp256r1");
        try {
            SWeatherProperties properties = baseProperties("development");
            when(properties.apns()).thenReturn(apns(key, 1, Duration.ofSeconds(15), "development",
                    "jp.saiyu.sweather"));
            ApnsJwtProvider jwt = new ApnsJwtProvider(properties, Clock.systemUTC());

            assertThatThrownBy(jwt::token)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Could not create APNs provider token")
                    .hasRootCauseMessage("APNs private key has not passed startup validation");
        } finally {
            Files.deleteIfExists(key);
        }
    }

    @Test
    void oversizedPrivateKeyFailsBeforeParsing() throws Exception {
        Path key = Files.createTempFile("apns-oversized", ".p8");
        try {
            Files.write(key, new byte[ProductionReadinessGate.MAX_APNS_PRIVATE_KEY_BYTES + 1]);
            if (Files.getFileStore(key).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(key, EnumSet.of(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            }
            SWeatherProperties properties = baseProperties("development");
            when(properties.apns()).thenReturn(apns(key, 1, Duration.ofSeconds(15), "development",
                    "jp.saiyu.sweather"));
            @SuppressWarnings("unchecked") ObjectProvider<AppAttestVerifier> attest = mock(ObjectProvider.class);
            @SuppressWarnings("unchecked") ObjectProvider<JmaBulletinNormalizer> normalizer = mock(ObjectProvider.class);

            assertThatThrownBy(() -> gate(properties, attest, normalizer)
                    .run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("16384 bytes");
        } finally {
            Files.deleteIfExists(key);
        }
    }

    @Test
    void apnsEnvironmentAndBundleMustMatchVerifiedInstallationNamespace() throws Exception {
        var key = createEcPrivateKey("secp256r1");
        try {
            SWeatherProperties properties = mock(SWeatherProperties.class);
            when(properties.collector()).thenReturn(new SWeatherProperties.Collector(false, Duration.ofMinutes(1),
                    Duration.ofSeconds(5), Duration.ofSeconds(15), 1, 1, Duration.ofHours(6), 1));
            when(properties.security()).thenReturn(new SWeatherProperties.Security("", "", "", "",
                    "jp.saiyu.sweather", "production", ""));
            when(properties.apns()).thenReturn(new SWeatherProperties.Apns(true, "team", "key",
                    "jp.saiyu.sweather", key.toString(), "sandbox", 1, Duration.ofSeconds(15)));
            @SuppressWarnings("unchecked") ObjectProvider<AppAttestVerifier> attest = mock(ObjectProvider.class);
            @SuppressWarnings("unchecked") ObjectProvider<JmaBulletinNormalizer> normalizer = mock(ObjectProvider.class);

            assertThatThrownBy(() -> gate(properties, attest, normalizer)
                    .run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("environment");

            when(properties.apns()).thenReturn(new SWeatherProperties.Apns(true, "team", "key",
                    "wrong.bundle", key.toString(), "production", 1, Duration.ofSeconds(15)));
            assertThatThrownBy(() -> gate(properties, attest, normalizer)
                    .run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("bundle ID");
        } finally {
            Files.deleteIfExists(key);
        }
    }

    private ProductionReadinessGate gate(SWeatherProperties properties,
                                         ObjectProvider<AppAttestVerifier> attest,
                                         ObjectProvider<JmaBulletinNormalizer> normalizer) {
        return new ProductionReadinessGate(properties, attest, normalizer,
                new ApnsJwtProvider(properties, Clock.systemUTC()));
    }

    private SWeatherProperties baseProperties(String environment) {
        SWeatherProperties properties = mock(SWeatherProperties.class);
        when(properties.collector()).thenReturn(new SWeatherProperties.Collector(false, Duration.ofMinutes(1),
                Duration.ofSeconds(5), Duration.ofSeconds(15), 1, 1, Duration.ofHours(6), 1));
        when(properties.security()).thenReturn(new SWeatherProperties.Security("", "", "", "",
                "jp.saiyu.sweather", environment, ""));
        return properties;
    }

    private SWeatherProperties.Apns apns(Path key, int workers, Duration timeout,
                                         String environment, String bundleId) {
        return new SWeatherProperties.Apns(true, "team", "key", bundleId, key.toString(), environment,
                workers, timeout);
    }

    private Path createEcPrivateKey(String curve) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec(curve));
        byte[] encoded = generator.generateKeyPair().getPrivate().getEncoded();
        String body = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(encoded);
        Path file = Files.createTempFile("apns-valid-key", ".p8");
        Files.writeString(file, "-----BEGIN PRIVATE KEY-----\n" + body
                + "\n-----END PRIVATE KEY-----\n", StandardCharsets.US_ASCII);
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(file, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        }
        return file;
    }

    private void assertInvalidApnsExecution(ProductionReadinessGate gate, SWeatherProperties properties,
                                            java.nio.file.Path key, int workers, Duration timeout,
                                            String message) {
        when(properties.apns()).thenReturn(new SWeatherProperties.Apns(true, "team", "key",
                "jp.saiyu.sweather", key.toString(), "development", workers, timeout));
        assertThatThrownBy(() -> gate.run(new DefaultApplicationArguments()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(message);
    }
}
