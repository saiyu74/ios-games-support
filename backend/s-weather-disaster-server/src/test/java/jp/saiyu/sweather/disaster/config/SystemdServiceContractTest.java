package jp.saiyu.sweather.disaster.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import org.junit.jupiter.api.Test;

class SystemdServiceContractTest {
    @Test
    void serviceRunsAsSweatherAfterTimeSynchronization() throws Exception {
        Path unit = Path.of(System.getProperty("user.dir"), "ops", "sweather-disaster.service");
        var lines = Files.readAllLines(unit);
        assertThat(lines).contains(
                "User=sweather",
                "Group=sweather",
                "After=network-online.target postgresql.service time-sync.target",
                "Wants=network-online.target time-sync.target",
                "ExecStartPre=/opt/sweather/bin/require-time-synchronized.sh",
                "Restart=on-failure",
                "StartLimitIntervalSec=0");
        assertThat(lines.indexOf("StartLimitIntervalSec=0"))
                .isGreaterThan(lines.indexOf("[Unit]"))
                .isLessThan(lines.indexOf("[Service]"));
        assertThat(lines.indexOf("ExecStartPre=/opt/sweather/bin/require-time-synchronized.sh"))
                .isGreaterThan(lines.indexOf("[Service]"));
    }

    @Test
    void startupCheckFailsClosedUntilTimedatectlReportsSynchronization() throws Exception {
        Path script = Path.of(System.getProperty("user.dir"), "ops", "require-time-synchronized.sh");
        assertThat(Files.isExecutable(script)).isTrue();
        Path fixture = Files.createTempFile("timedatectl-fixture", ".sh");
        try {
            Files.writeString(fixture, "#!/bin/sh\nprintf '%s\\n' \"$SWEATHER_TIME_SYNC_FIXTURE\"\n");
            Files.setPosixFilePermissions(fixture, EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE));

            assertThat(run(script, fixture, "yes")).isZero();
            assertThat(run(script, fixture, "no")).isNotZero();
            assertThat(run(script, fixture, "")).isNotZero();
        } finally {
            Files.deleteIfExists(fixture);
        }
    }

    private int run(Path script, Path fixture, String status) throws Exception {
        ProcessBuilder process = new ProcessBuilder(script.toString(), fixture.toString());
        process.environment().put("SWEATHER_TIME_SYNC_FIXTURE", status);
        return process.redirectErrorStream(true).start().waitFor();
    }
}
