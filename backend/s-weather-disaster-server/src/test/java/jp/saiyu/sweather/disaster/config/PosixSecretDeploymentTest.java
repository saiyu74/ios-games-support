package jp.saiyu.sweather.disaster.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.images.builder.Transferable;

@EnabledIf("dockerAvailableOrRequired")
@Testcontainers
class PosixSecretDeploymentTest {
    @Container
    static final GenericContainer<?> LINUX = new GenericContainer<>("postgres:18-alpine")
            .withCommand("sh", "-c", "sleep infinity");

    @Test
    void rootSweatherPermissionsAreReadableOnlyByTheServiceGroup() throws Exception {
        assertThat(LINUX.execInContainer("sh", "-c",
                "addgroup -S sweather && adduser -S -D -H -G sweather sweather"
                        + " && addgroup -S outsider && adduser -S -D -H -G outsider outsider"
                        + " && mkdir -p /etc/sweather && chown root:sweather /etc/sweather"
                        + " && chmod 0750 /etc/sweather").getExitCode()).isZero();
        LINUX.copyFileToContainer(Transferable.of("fixture", 0640), "/etc/sweather/AuthKey.p8");
        assertThat(LINUX.execInContainer("sh", "-c",
                "chown root:sweather /etc/sweather/AuthKey.p8 && chmod 0640 /etc/sweather/AuthKey.p8")
                .getExitCode()).isZero();

        String[] file = stat("/etc/sweather/AuthKey.p8");
        String[] directory = stat("/etc/sweather");
        assertThatCode(() -> ProductionReadinessGate.requireSafePosixPrivateKey(
                PosixFilePermissions.fromString(file[0]), file[1], file[2], true))
                .doesNotThrowAnyException();
        assertThatCode(() -> ProductionReadinessGate.requireSafePosixSecretDirectory(
                PosixFilePermissions.fromString(directory[0]), directory[1], directory[2]))
                .doesNotThrowAnyException();
        assertThat(LINUX.execInContainer("su", "sweather", "-s", "/bin/sh", "-c",
                "test -r /etc/sweather/AuthKey.p8").getExitCode()).isZero();
        assertThat(LINUX.execInContainer("su", "outsider", "-s", "/bin/sh", "-c",
                "test -r /etc/sweather/AuthKey.p8").getExitCode()).isNotZero();

        assertThat(LINUX.execInContainer("chown", "root:outsider", "/etc/sweather/AuthKey.p8")
                .getExitCode()).isZero();
        String[] wrongGroup = stat("/etc/sweather/AuthKey.p8");
        assertThatThrownBy(() -> ProductionReadinessGate.requireSafePosixPrivateKey(
                PosixFilePermissions.fromString(wrongGroup[0]), wrongGroup[1], wrongGroup[2], true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("root:sweather");
    }

    private String[] stat(String path) throws Exception {
        var result = LINUX.execInContainer("stat", "-c", "%A|%U|%G", path);
        assertThat(result.getExitCode()).isZero();
        String[] fields = result.getStdout().trim().split("\\|");
        fields[0] = fields[0].substring(1);
        return fields;
    }

    static boolean dockerAvailableOrRequired() {
        if (Boolean.getBoolean("sweather.requireDockerDeploymentTest")) return true;
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
}
