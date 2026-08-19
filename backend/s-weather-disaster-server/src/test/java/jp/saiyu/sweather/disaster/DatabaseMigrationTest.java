package jp.saiyu.sweather.disaster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.Base64;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.web.servlet.MockMvc;
import jp.saiyu.sweather.disaster.api.DeviceApiModels.*;
import jp.saiyu.sweather.disaster.api.ApiException;
import jp.saiyu.sweather.disaster.domain.DisasterKind;
import jp.saiyu.sweather.disaster.domain.NotificationPurpose;
import jp.saiyu.sweather.disaster.normalizer.EventPublisher;
import jp.saiyu.sweather.disaster.normalizer.NormalizedEvent;
import jp.saiyu.sweather.disaster.persistence.DeliveryJobRepository;
import jp.saiyu.sweather.disaster.persistence.RawBulletinRepository;
import jp.saiyu.sweather.disaster.persistence.CategoryHaltRepository;
import jp.saiyu.sweather.disaster.service.RetentionService;
import jp.saiyu.sweather.disaster.security.RequestAuthenticator;
import jp.saiyu.sweather.disaster.security.CategoryClearApprovalVerifier;
import jp.saiyu.sweather.disaster.collector.SafeXml;
import jp.saiyu.sweather.disaster.normalizer.JmaBulletinNormalizer;
import jp.saiyu.sweather.disaster.service.IdempotencyService;
import jp.saiyu.sweather.disaster.service.InstallationService;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import org.springframework.http.MediaType;
import org.springframework.transaction.support.TransactionTemplate;
import org.flywaydb.core.Flyway;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class DatabaseMigrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("sweather.security.token-encryption-key-base64", () -> key);
        registry.add("sweather.security.token-hash-key-base64", () -> key);
        registry.add("sweather.security.idempotency-key-base64", () -> key);
        registry.add("sweather.security.cursor-key-base64", () -> key);
        registry.add("sweather.security.expected-environment", () -> "development");
        registry.add("sweather.security.development-proof", () -> "x".repeat(32));
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired InstallationService installations;
    @Autowired IdempotencyService idempotency;
    @Autowired EventPublisher eventPublisher;
    @Autowired DeliveryJobRepository deliveryJobs;
    @Autowired Clock clock;
    @Autowired MockMvc mockMvc;
    @Autowired RawBulletinRepository rawBulletins;
    @Autowired CategoryHaltRepository categoryHalts;
    @Autowired RetentionService retention;
    @Autowired RequestAuthenticator authenticator;
    @Autowired DataSource dataSource;
    @Autowired TransactionTemplate transactions;

    @Test
    void flywayCreatesBaselineAndAllFeedRows() {
        assertThat(jdbc.queryForObject("select count(*) from flyway_schema_history where success", Integer.class))
                .isPositive();
        assertThat(jdbc.queryForObject("select count(*) from feed_state", Integer.class)).isEqualTo(6);
        assertThat(jdbc.queryForObject("select last_committed_event_sequence from event_publish_watermark", Long.class))
                .isNotNegative();
    }

    @Test
    void flywayUpgradesExistingV1DataThroughCurrentSchema() throws Exception {
        String schema = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        try {
            Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                    .schemas(schema).defaultSchema(schema).target("1").load().migrate();
            try (var connection = java.sql.DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = connection.prepareStatement("""
                    INSERT INTO %s.raw_bulletin(raw_bulletin_id,source_entry_id,source_url,feed_id,fetched_at,http_status,
                      compressed_original_bytes,original_size,content_sha256,parser_version,disposition)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?)
                    """.formatted(schema))) {
                Instant fetched = Instant.parse("2026-01-02T03:04:05Z");
                statement.setObject(1, UUID.randomUUID());
                statement.setString(2, "urn:upgrade:fixture");
                statement.setString(3, "https://www.data.jma.go.jp/developer/xml/fixture.xml");
                statement.setString(4, "eqvol");
                statement.setObject(5, java.time.OffsetDateTime.ofInstant(fetched, java.time.ZoneOffset.UTC));
                statement.setInt(6, 200);
                statement.setBytes(7, new byte[]{1});
                statement.setInt(8, 0);
                statement.setBytes(9, new byte[32]);
                statement.setString(10, "fixture");
                statement.setString(11, "quarantined");
                statement.executeUpdate();
            }
            Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                    .schemas(schema).defaultSchema(schema).load().migrate();
            try (var connection = java.sql.DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = connection.createStatement()) {
                try (var rs = statement.executeQuery("SELECT fetched_at=last_audited_at FROM " + schema
                        + ".raw_bulletin WHERE source_entry_id='urn:upgrade:fixture'")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getBoolean(1)).isTrue();
                }
                try (var rs = statement.executeQuery("SELECT count(*) FROM " + schema
                        + ".delivery_category_halt")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).isZero();
                }
            }
        } finally {
            try (var connection = java.sql.DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    @Test
    void installationLifecycleAndSuccessfulIdempotentReplayUseRealPostgres() {
        UUID id = UUID.randomUUID();
        var registration = new RegistrationRequest(id, "a".repeat(64), "development", "3.1.0", "normal", "fixture");
        String registerKey = "r".repeat(43);
        InstallationResponse created = idempotency.execute(registerKey, "register", id, null, registration, 201,
                InstallationResponse.class, () -> installations.register(registration));
        InstallationResponse replay = idempotency.execute(registerKey, "register", id, null, registration, 201,
                InstallationResponse.class, () -> { throw new AssertionError("must replay"); });
        assertThat(replay.generation()).isEqualTo(created.generation());
        assertThat(jdbc.queryForObject("""
                select expires_at='infinity'::timestamptz from device_mutation_idempotency
                where operation='register' and device_id=?
                """, Boolean.class, id)).isTrue();

        var subscription = new SubscriptionRequest(created.generation(), List.of("13"), "4",
                Set.of(DisasterKind.earthquake), true, "v1.development-placeholder");
        PrepareResponse prepared = installations.prepare(id, subscription);
        ActivationResponse active = installations.activate(id, new ActivateRequest(created.generation(),
                prepared.activationID(), prepared.subscriptionRevision(), prepared.productPolicyVersion(), Set.of()));
        assertThat(active.state()).isEqualTo("active");

        SubscriptionResponse updated = installations.updateSubscription(id, subscription, active.subscriptionRevision());
        assertThat(updated.subscriptionRevision()).isEqualTo(active.subscriptionRevision() + 1);
        InstallationResponse tokenUpdated = installations.updateToken(id,
                new TokenUpdateRequest(created.generation(), "b".repeat(64), "3.1.1"), active.installationRevision());
        installations.delete(id, new DeleteRequest(created.generation()), tokenUpdated.installationRevision());
        assertThat(installations.get(id).state()).isEqualTo("disabled");
        assertThat(jdbc.queryForObject("""
                select expires_at<'infinity'::timestamptz from device_mutation_idempotency
                where operation='register' and device_id=?
                """, Boolean.class, id)).isTrue();
    }

    @Test
    void registrationHttpReplayReturnsReplayHeader() throws Exception {
        UUID id = UUID.randomUUID();
        String key = "h".repeat(43);
        String body = "{\"installationID\":\"" + id + "\",\"apnsToken\":\"" + "9".repeat(64)
                + "\",\"environment\":\"development\",\"appVersion\":\"3.1.0\","
                + "\"registrationPurpose\":\"normal\",\"attestationObject\":\"fixture\"}";

        mockMvc.perform(post("/v1/installations").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Idempotency-Key", key)
                        .header("X-SWeather-Development-Proof", "x".repeat(32)))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Idempotency-Replayed"));
        mockMvc.perform(post("/v1/installations").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Idempotency-Key", key)
                        .header("X-SWeather-Development-Proof", "x".repeat(32)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotency-Replayed", "true"));
        mockMvc.perform(post("/v1/installations").contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("3.1.0", "3.1.1"))
                        .header("Idempotency-Key", key)
                        .header("X-SWeather-Development-Proof", "x".repeat(32)))
                .andExpect(status().isConflict());
    }

    @Test
    void prepareHttpReplayReturnsReplayHeader() throws Exception {
        UUID id = UUID.randomUUID();
        InstallationResponse created = installations.register(registration(id, "8"));
        String key = "p".repeat(43);
        String body = "{\"generation\":\"" + created.generation() + "\",\"prefectureCodes\":[\"13\"],"
                + "\"minimumIntensity\":\"4\",\"enabledKinds\":[\"earthquake\"],"
                + "\"timeSensitiveAllowed\":true,\"productPolicyVersion\":\"v1.development-placeholder\"}";

        mockMvc.perform(post("/v1/installations/" + id + "/subscriptions/prepare")
                        .contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Idempotency-Key", key)
                        .header("X-SWeather-Development-Proof", "x".repeat(32)))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Idempotency-Replayed"));
        mockMvc.perform(post("/v1/installations/" + id + "/subscriptions/prepare")
                        .contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Idempotency-Key", key)
                        .header("X-SWeather-Development-Proof", "x".repeat(32)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotency-Replayed", "true"));
    }

    @Test
    void sameTokenUpdateKeepsCurrentInstallationActiveAndAdvancesTokenVersion() {
        ActiveFixture fixture = activeInstallation("c");
        var event = eventPublisher.publish(normalized("source-same-token", "semantic-same-token"));
        Long before = jdbc.queryForObject("select token_version from device_installation where device_id=?",
                Long.class, fixture.deviceId());

        InstallationResponse updated = installations.updateToken(fixture.deviceId(),
                new TokenUpdateRequest(fixture.generation(), "c".repeat(64), "3.1.1"),
                fixture.installationRevision());

        assertThat(updated.state()).isEqualTo("active");
        assertThat(jdbc.queryForObject("select token_version from device_installation where device_id=?",
                Long.class, fixture.deviceId())).isEqualTo(before + 1);
        assertThat(jdbc.queryForObject("select token_version from delivery_job where event_id=? and device_id=?",
                Long.class, event.eventId(), fixture.deviceId())).isEqualTo(before + 1);
        jdbc.update("delete from delivery_job where event_id=?", event.eventId());
    }

    @Test
    void apnsInvalidationTimestampCannotDisableARegistrationMadeLater() {
        ActiveFixture fixture = activeInstallation("8");
        long version = jdbc.queryForObject("select token_version from device_installation where device_id=?",
                Long.class, fixture.deviceId());
        Instant registeredAt = jdbc.queryForObject("select token_registered_at from device_installation where device_id=?",
                java.sql.Timestamp.class, fixture.deviceId()).toInstant();

        assertThat(deliveryJobs.disableInstallationIfTokenVersion(fixture.deviceId(), version,
                registeredAt.minusMillis(1), registeredAt.plusSeconds(1))).isFalse();
        assertThat(installations.get(fixture.deviceId()).state()).isEqualTo("active");
        assertThat(deliveryJobs.disableInstallationIfTokenVersion(fixture.deviceId(), version,
                registeredAt, registeredAt.plusSeconds(1))).isTrue();
        assertThat(installations.get(fixture.deviceId()).state()).isEqualTo("disabled");
    }

    @Test
    void movingTokenDisablesOldInstallationAndRemovesItsPendingState() {
        ActiveFixture old = activeInstallation("7");
        var event = eventPublisher.publish(normalized("source-move", "semantic-move"));
        int queuedBefore = jdbc.queryForObject("select count(*) from delivery_job where device_id=? and state='queued'",
                Integer.class, old.deviceId());
        assertThat(queuedBefore).isPositive();

        UUID replacement = UUID.randomUUID();
        installations.register(registration(replacement, "7"));

        assertThat(installations.get(old.deviceId()).state()).isEqualTo("disabled");
        assertThat(jdbc.queryForObject("select count(*) from disaster_subscription where device_id=?",
                Integer.class, old.deviceId())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from prepared_delivery_candidate where device_id=?",
                Integer.class, old.deviceId())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from delivery_job where device_id=? and state='cancelled'",
                Integer.class, old.deviceId())).isEqualTo(queuedBefore);
        jdbc.update("delete from delivery_job where event_id=?", event.eventId());
    }

    @Test
    void webBoundaryRejectsOversizedBodyAndRateLimitsChallenges() throws Exception {
        mockMvc.perform(post("/v1/installations").contentType(MediaType.APPLICATION_JSON)
                        .content(new byte[64 * 1024 + 1]))
                .andExpect(status().isPayloadTooLarge());

        UUID installation = UUID.randomUUID();
        for (int i = 0; i < 10; i++) {
            String json = "{\"purpose\":\"attestation\",\"environment\":\"development\"," +
                    "\"installationID\":\"" + installation + "\",\"requestID\":\"" + UUID.randomUUID() + "\"}";
            mockMvc.perform(post("/v1/disaster-attest/challenges").contentType(MediaType.APPLICATION_JSON).content(json))
                    .andExpect(status().isOk());
        }
        String limited = "{\"purpose\":\"attestation\",\"environment\":\"development\"," +
                "\"installationID\":\"" + installation + "\",\"requestID\":\"" + UUID.randomUUID() + "\"}";
        mockMvc.perform(post("/v1/disaster-attest/challenges").contentType(MediaType.APPLICATION_JSON).content(limited))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void rawBulletinAuditDetectsContentMutationWithoutUpdatedChange() {
        String entry = "urn:test:" + UUID.randomUUID();
        Instant now = clock.instant();
        byte[] first = "<Report><Title>地震情報</Title></Report>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var metadata = new SafeXml.BulletinMetadata("地震情報", "event", "1", now.toString(), "発表");
        assertThat(rawBulletins.storeQuarantined(entry, "same-updated", "https://www.data.jma.go.jp/developer/xml/test.xml",
                "eqvol", 200, "application/xml", "etag-1", null, first, metadata, "v1", now)).isFalse();
        rawBulletins.markDisposition(entry, first, JmaBulletinNormalizer.Disposition.ignored);

        var due = rawBulletins.dueAudits(now.plus(Duration.ofHours(7)), Duration.ofHours(6), 25).stream()
                .filter(value -> value.sourceEntryId().equals(entry)).findFirst().orElseThrow();
        rawBulletins.touchAudit(due, now.plus(Duration.ofHours(7)), "etag-1", null);
        assertThat(rawBulletins.dueAudits(now.plus(Duration.ofHours(7)), Duration.ofHours(6), 25).stream()
                .noneMatch(value -> value.sourceEntryId().equals(entry))).isTrue();
        assertThat(rawBulletins.storeQuarantined(entry, "same-updated", "https://www.data.jma.go.jp/developer/xml/test.xml",
                "eqvol", 200, "application/xml", "etag-1", null, first, metadata, "v1",
                now.plus(Duration.ofHours(7)))).isFalse();
        assertThat(rawBulletins.alreadyStored(entry, "same-updated")).isTrue();
        assertThat(rawBulletins.verifiedOriginal(entry,
                jp.saiyu.sweather.disaster.crypto.CryptoSupport.sha256(first))).isEqualTo(first);
        rawBulletins.markDisposition(entry, first, JmaBulletinNormalizer.Disposition.ignored);

        byte[] changed = "<Report><Title>変更された地震情報</Title></Report>"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(rawBulletins.storeQuarantined(entry, "same-updated", "https://www.data.jma.go.jp/developer/xml/test.xml",
                "eqvol", 200, "application/xml", "etag-2", null, changed, metadata, "v1",
                now.plus(Duration.ofHours(7)))).isTrue();
    }

    @Test
    void cleanupInstallationFinalizesToDisabledAfterThirtyFiveDays() {
        UUID id = UUID.randomUUID();
        installations.register(new RegistrationRequest(id, "5".repeat(64), "development", "3.1.0",
                "cleanup", "fixture"));
        jdbc.update("update device_installation set cleanup_expires_at=now()-interval '1 second' where device_id=?", id);

        retention.cleanup();

        assertThat(installations.get(id).state()).isEqualTo("cleanupExpired");
        assertThat(jdbc.queryForObject("select cleanup_expires_at>now()+interval '34 days' " +
                "from device_installation where device_id=?", Boolean.class, id)).isTrue();
        jdbc.update("update device_installation set cleanup_expires_at=now()-interval '1 second' where device_id=?", id);
        retention.cleanup();
        assertThat(installations.get(id).state()).isEqualTo("disabled");
    }

    @Test
    void concurrentDifferentBytesForSameEntryCannotBothMissInvariantViolation() throws Exception {
        String entry = "urn:concurrent:" + UUID.randomUUID();
        Instant now = clock.instant();
        var metadata = new SafeXml.BulletinMetadata("地震情報", "event", "1", now.toString(), "発表");
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        try {
            var first = pool.submit(() -> {
                start.await();
                return rawBulletins.storeQuarantined(entry, null,
                        "https://www.data.jma.go.jp/developer/xml/a.xml", "eqvol", 200, "application/xml",
                        null, null, "<Report><Title>A</Title></Report>".getBytes(
                                java.nio.charset.StandardCharsets.UTF_8), metadata, "v1", now);
            });
            var second = pool.submit(() -> {
                start.await();
                return rawBulletins.storeQuarantined(entry, null,
                        "https://www.data.jma.go.jp/developer/xml/b.xml", "eqvol", 200, "application/xml",
                        null, null, "<Report><Title>B</Title></Report>".getBytes(
                                java.nio.charset.StandardCharsets.UTF_8), metadata, "v1", now);
            });
            start.countDown();
            assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(false, true);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void rawRetentionDeletesRegularAfterNinetyDaysAndOnlyReviewedQuarantineAfterOneYear() {
        Instant now = clock.instant();
        Instant old = now.minus(Duration.ofDays(400));
        var metadata = new SafeXml.BulletinMetadata("地震情報", "event", "1", old.toString(), "発表");
        byte[] regular = "<Report><Title>regular</Title></Report>"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] quarantine = "<Report><Title>quarantine</Title></Report>"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String regularEntry = "urn:retention:regular:" + UUID.randomUUID();
        String quarantineEntry = "urn:retention:quarantine:" + UUID.randomUUID();
        rawBulletins.storeQuarantined(regularEntry, null,
                "https://www.data.jma.go.jp/developer/xml/regular.xml", "eqvol", 200,
                "application/xml", null, null, regular, metadata, "v1", old);
        rawBulletins.markDisposition(regularEntry, regular, JmaBulletinNormalizer.Disposition.ignored);
        rawBulletins.storeQuarantined(quarantineEntry, null,
                "https://www.data.jma.go.jp/developer/xml/quarantine.xml", "eqvol", 200,
                "application/xml", null, null, quarantine, metadata, "v1", old);

        assertThat(rawBulletins.deleteExpiredRegular(now.minus(Duration.ofDays(90)), 100)).isPositive();
        assertThat(jdbc.queryForObject("select count(*) from raw_bulletin where source_entry_id=?",
                Integer.class, regularEntry)).isZero();
        assertThat(rawBulletins.deleteReviewedQuarantine(now.minus(Duration.ofDays(365)), 100)).isZero();
        rawBulletins.markQuarantineReviewed(quarantineEntry, now);
        assertThat(rawBulletins.deleteReviewedQuarantine(now.minus(Duration.ofDays(365)), 100)).isEqualTo(1);
    }

    @Test
    void failedMutationIsReplayedWithoutRunningActionAgain() {
        UUID deviceId = UUID.randomUUID();
        String key = "f".repeat(43);
        ApiException failure = new ApiException(org.springframework.http.HttpStatus.CONFLICT,
                "product_policy_unsupported", "unsupported", false,
                jp.saiyu.sweather.disaster.api.RecoveryAction.updateApp, null, java.util.Map.of("version", "old"));
        assertThatThrownBy(() -> idempotency.execute(key, "prepare", deviceId, null, java.util.Map.of("a", 1),
                200, String.class, () -> { throw failure; }))
                .isInstanceOfSatisfying(ApiException.class,
                        value -> assertThat(value.code()).isEqualTo("product_policy_unsupported"));
        assertThatThrownBy(() -> idempotency.execute(key, "prepare", deviceId, null, java.util.Map.of("a", 1),
                200, String.class, () -> { throw new AssertionError("must replay stored failure"); }))
                .isInstanceOfSatisfying(ApiException.class,
                        value -> assertThat(value.code()).isEqualTo("product_policy_unsupported"));
    }

    @Test
    void expiredIdempotencyIsDeletedUnderLockAndDoesNotReplay() {
        UUID deviceId = UUID.randomUUID();
        String key = "e".repeat(43);
        assertThat(idempotency.execute(key, "expiry", deviceId, null, java.util.Map.of("a", 1),
                200, String.class, () -> "old")).isEqualTo("old");
        jdbc.update("update device_mutation_idempotency set expires_at=now()-interval '1 second' " +
                "where device_id=? and operation='expiry'", deviceId);

        assertThat(idempotency.completedReplayMatches(key, "expiry", deviceId, null,
                java.util.Map.of("a", 1))).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from device_mutation_idempotency " +
                "where device_id=? and operation='expiry'", Integer.class, deviceId)).isZero();
        assertThat(idempotency.execute(key, "expiry", deviceId, null, java.util.Map.of("a", 1),
                200, String.class, () -> "new")).isEqualTo("new");
    }

    @Test
    void completedReplayLookupOwnsAdvisoryLockForItsWholeTransaction() throws Exception {
        UUID deviceId = UUID.randomUUID();
        String key = "l".repeat(43);
        idempotency.execute(key, "lock-scope", deviceId, null, java.util.Map.of("a", 1),
                200, String.class, () -> "old");
        jdbc.update("update device_mutation_idempotency set expires_at=now()-interval '1 second' " +
                "where device_id=? and operation='lock-scope'", deviceId);
        byte[] keyHmac = jp.saiyu.sweather.disaster.crypto.CryptoSupport.hmacSha256(
                new byte[32], key.getBytes(StandardCharsets.UTF_8));
        long advisoryKey = ByteBuffer.wrap(keyHmac).getLong();

        try (var rowBlocker = dataSource.getConnection()) {
            rowBlocker.setAutoCommit(false);
            try (var statement = rowBlocker.prepareStatement("""
                    SELECT 1 FROM device_mutation_idempotency
                    WHERE key_version='v1' AND key_hmac=? FOR UPDATE
                    """)) {
                statement.setBytes(1, keyHmac);
                assertThat(statement.executeQuery().next()).isTrue();
            }

            CompletableFuture<Boolean> lookup = CompletableFuture.supplyAsync(() ->
                    idempotency.completedReplayMatches(key, "lock-scope", deviceId, null,
                            java.util.Map.of("a", 1)));
            boolean transactionLockObserved = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!transactionLockObserved && System.nanoTime() < deadline) {
                try (var observer = dataSource.getConnection();
                     var statement = observer.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
                    statement.setLong(1, advisoryKey);
                    try (var result = statement.executeQuery()) {
                        result.next();
                        if (result.getBoolean(1)) {
                            try (var unlock = observer.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                                unlock.setLong(1, advisoryKey);
                                unlock.execute();
                            }
                        } else {
                            transactionLockObserved = true;
                        }
                    }
                }
                if (!transactionLockObserved) Thread.sleep(10);
            }
            try {
                assertThat(transactionLockObserved).isTrue();
            } finally {
                rowBlocker.commit();
            }
            assertThat(lookup.get(3, TimeUnit.SECONDS)).isFalse();
        }
    }

    @Test
    void authenticatedFailureCommitsReplayRecordButRollsBackPartialMutation() {
        UUID deviceId = UUID.randomUUID();
        String key = "z".repeat(43);
        long before = jdbc.queryForObject(
                "select last_committed_event_sequence from event_publish_watermark where singleton_id=1", Long.class);
        jakarta.servlet.http.HttpServletRequest request = org.mockito.Mockito.mock(
                jakarta.servlet.http.HttpServletRequest.class);
        org.mockito.Mockito.when(request.getHeader("X-SWeather-Development-Proof")).thenReturn("x".repeat(32));
        ApiException failure = ApiException.of(org.springframework.http.HttpStatus.CONFLICT, "state_conflict",
                jp.saiyu.sweather.disaster.api.RecoveryAction.fetchInstallation, "fixture");

        assertThatThrownBy(() -> authenticator.authenticated(request, deviceId, context ->
                idempotency.execute(key, "authenticatedFailure", deviceId, null, java.util.Map.of("a", 1),
                        200, String.class, () -> {
                            jdbc.update("update event_publish_watermark set last_committed_event_sequence=" +
                                    "last_committed_event_sequence+10 where singleton_id=1");
                            throw failure;
                        }))).isInstanceOfSatisfying(ApiException.class,
                value -> assertThat(value.code()).isEqualTo("state_conflict"));

        assertThat(jdbc.queryForObject(
                "select last_committed_event_sequence from event_publish_watermark where singleton_id=1", Long.class))
                .isEqualTo(before);
        assertThat(jdbc.queryForObject("select count(*) from device_mutation_idempotency " +
                "where device_id=? and operation='authenticatedFailure'", Integer.class, deviceId)).isEqualTo(1);
    }

    @Test
    void idempotencyCanonicalizesNestedCollectionOrder() {
        UUID deviceId = UUID.randomUUID();
        UUID generation = UUID.randomUUID();
        var first = new SubscriptionRequest(generation, List.of("13", "01"), "4",
                new LinkedHashSet<>(List.of(DisasterKind.earthquake, DisasterKind.tsunami)), true, "v1");
        var reordered = new SubscriptionRequest(generation, List.of("01", "13"), "4",
                new LinkedHashSet<>(List.of(DisasterKind.tsunami, DisasterKind.earthquake)), true, "v1");
        String key = "o".repeat(43);
        assertThat(idempotency.execute(key, "canonical", deviceId, generation, first, 200, String.class,
                () -> "stored")).isEqualTo("stored");
        assertThat(idempotency.execute(key, "canonical", deviceId, generation, reordered, 200, String.class,
                () -> { throw new AssertionError("must replay canonical request"); })).isEqualTo("stored");
    }

    @Test
    void getSynchronouslyExpiresPreparedInstallation() {
        UUID id = UUID.randomUUID();
        InstallationResponse created = installations.register(registration(id, "d"));
        installations.prepare(id, subscription(created.generation()));
        jdbc.update("update device_installation set prepared_expires_at=now()-interval '1 second' where device_id=?", id);

        assertThat(installations.get(id).state()).isEqualTo("inactive");
        assertThat(jdbc.queryForObject("select count(*) from prepared_delivery_candidate where device_id=?",
                Integer.class, id)).isZero();
    }

    @Test
    void publishMatchesActiveSubscriptionAndCreatesVersionBoundJob() {
        ActiveFixture fixture = activeInstallation("e");
        long tokenVersion = jdbc.queryForObject("select token_version from device_installation where device_id=?",
                Long.class, fixture.deviceId());

        var event = eventPublisher.publish(normalized("source-1", "semantic-1"));

        assertThat(event.eventSequence()).isPositive();
        assertThat(jdbc.queryForObject("select count(*) from affected_region where event_id=? and revision=?",
                Integer.class, event.eventId(), event.revision())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select token_version from delivery_job where event_id=? and device_id=?",
                Long.class, event.eventId(), fixture.deviceId())).isEqualTo(tokenVersion);
        assertThat(eventPublisher.publish(normalized("source-1", "semantic-1")).eventSequence())
                .isEqualTo(event.eventSequence());
        jdbc.update("delete from delivery_job where event_id=?", event.eventId());
    }

    @Test
    void eventFromDifferentProductPolicyIsNotDelivered() {
        ActiveFixture fixture = activeInstallation("9");
        NormalizedEvent base = normalized("source-policy", "semantic-policy");
        NormalizedEvent otherPolicy = new NormalizedEvent(base.semanticEventId(), base.sourceVersionKey(), "v2",
                base.kind(), base.notificationPurpose(), base.issuedAt(), base.observedAt(), base.status(),
                base.severity(), base.title(), base.bodySummary(), base.sourceUrl(), base.contentHash(), base.regions());

        var event = eventPublisher.publish(otherPolicy);

        assertThat(jdbc.queryForObject("select count(*) from delivery_job where event_id=? and device_id=?",
                Integer.class, event.eventId(), fixture.deviceId())).isZero();
    }

    @Test
    void haltedCategoryCreatesNoDeliveryJobsUntilOperatorClearsIt() {
        ActiveFixture fixture = activeInstallation("6");
        Instant now = clock.instant();
        categoryHalts.halt(Set.of(DisasterKind.earthquake), "content_invariant_violation", "fixture", now);
        try {
            var haltedEvent = eventPublisher.publish(normalized("source-halted", "semantic-halted"));
            assertThat(jdbc.queryForObject("select count(*) from delivery_job where event_id=? and device_id=?",
                    Integer.class, haltedEvent.eventId(), fixture.deviceId())).isZero();
        } finally {
            byte[] sourceHash = categoryHalts.activeSourceHash(DisasterKind.earthquake).orElseThrow();
            var operator = new CategoryClearApprovalVerifier.Approval(fill((byte) 1), fill((byte) 2));
            var approver = new CategoryClearApprovalVerifier.Approval(fill((byte) 3), fill((byte) 4));
            assertThat(categoryHalts.reviewedClear(DisasterKind.earthquake, sourceHash, operator, approver,
                    now.plusSeconds(1))).isTrue();
            assertThat(jdbc.queryForObject("select count(*) from delivery_category_halt_audit where category=?",
                    Integer.class, DisasterKind.earthquake.name())).isEqualTo(1);

            categoryHalts.halt(Set.of(DisasterKind.earthquake), "content_invariant_violation", "fixture",
                    now.plusSeconds(2));
            byte[] repeatedSourceHash = categoryHalts.activeSourceHash(DisasterKind.earthquake).orElseThrow();
            assertThatThrownBy(() -> categoryHalts.reviewedClear(DisasterKind.earthquake, repeatedSourceHash,
                    operator, approver, now.plusSeconds(3)))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(categoryHalts.isHalted(DisasterKind.earthquake)).isTrue();

            var replacementOperator = new CategoryClearApprovalVerifier.Approval(fill((byte) 5), fill((byte) 6));
            var replacementApprover = new CategoryClearApprovalVerifier.Approval(fill((byte) 7), fill((byte) 8));
            assertThat(categoryHalts.reviewedClear(DisasterKind.earthquake, repeatedSourceHash,
                    replacementOperator, replacementApprover, now.plusSeconds(4))).isTrue();
        }
    }

    @Test
    void staleTokenResponseCannotDisableNewTokenAndRecoveryWaitsForLeaseExpiry() {
        ActiveFixture fixture = activeInstallation("1");
        var event = eventPublisher.publish(normalized("source-2", "semantic-2"));
        Instant now = clock.instant();
        var claim = deliveryJobs.claim("test", now, Duration.ofMinutes(5)).orElseThrow();
        var dispatch = deliveryJobs.beginDispatch(claim, now).orElseThrow();
        assertThat(deliveryJobs.commitStreamStart(dispatch, now)).isTrue();

        InstallationResponse updated = installations.updateToken(fixture.deviceId(),
                new TokenUpdateRequest(fixture.generation(), "2".repeat(64), "3.1.2"),
                fixture.installationRevision());
        assertThat(deliveryJobs.disableInstallationIfTokenVersion(fixture.deviceId(), dispatch.tokenVersion(), null, now))
                .isFalse();
        assertThat(updated.state()).isEqualTo("active");

        deliveryJobs.recover(now.plusSeconds(1));
        assertThat(jdbc.queryForObject("select state from delivery_job where job_id=?", String.class,
                dispatch.jobId())).isEqualTo("dispatching");
        deliveryJobs.recover(now.plus(Duration.ofMinutes(6)));
        assertThat(jdbc.queryForObject("select state from delivery_job where job_id=?", String.class,
                dispatch.jobId())).isEqualTo("deliveryOutcomeUnknown");
    }

    @Test
    void clockFailureImmediatelyAfterClaimRequeuesAtomicallyWithoutConsumingAttempt() {
        ActiveFixture fixture = activeInstallation("b");
        var event = eventPublisher.publish(normalized("source-clock-claim", "semantic-clock-claim"));
        Instant now = clock.instant();
        var claim = deliveryJobs.claim("clock-claim", now, Duration.ofSeconds(45)).orElseThrow();
        java.sql.Timestamp originalNextAttempt = jdbc.queryForObject(
                "select next_attempt_at from delivery_job where job_id=?", java.sql.Timestamp.class, claim.jobId());

        transactions.executeWithoutResult(status ->
                deliveryJobs.deferClaimedBeforeTransport(claim, "clock_integrity_failure"));

        assertThat(jdbc.queryForMap("select state,transport_state,attempt_count,apns_reason,claim_token,"
                + "claimed_by,leased_until,next_attempt_at from delivery_job where job_id=?", claim.jobId()))
                .containsEntry("state", "queued")
                .containsEntry("transport_state", null)
                .containsEntry("attempt_count", 0)
                .containsEntry("apns_reason", "clock_integrity_failure")
                .containsEntry("claim_token", null)
                .containsEntry("claimed_by", null)
                .containsEntry("leased_until", null)
                .containsEntry("next_attempt_at", originalNextAttempt);
        jdbc.update("delete from delivery_job where event_id=? and device_id=?", event.eventId(), fixture.deviceId());
    }

    @Test
    void clockFailureBeforeStreamStartRequeuesWithoutConsumingAnAttempt() {
        ActiveFixture fixture = activeInstallation("c");
        Instant now = clock.instant();
        UUID jobId = UUID.randomUUID();
        UUID claimToken = UUID.randomUUID();
        UUID apnsId = UUID.randomUUID();
        long tokenVersion = jdbc.queryForObject("select token_version from device_installation where device_id=?",
                Long.class, fixture.deviceId());
        long subscriptionRevision = jdbc.queryForObject(
                "select subscription_revision from disaster_subscription where device_id=?",
                Long.class, fixture.deviceId());
        jdbc.update("""
                INSERT INTO delivery_job(job_id,device_id,installation_generation,token_version,
                  subscription_revision,notification_purpose,collapse_id,payload,payload_hash,state,
                  transport_state,attempt_count,next_attempt_at,expiration_at,claim_token,claimed_by,
                  leased_until,dispatch_started_at,apns_id,created_at,updated_at)
                VALUES(?,?,?,?,?,'initial','clock.initial','{}'::jsonb,?,'dispatching',
                  'prepared',1,?,?,?,?,?,?,?, ?,?)
                """, jobId, fixture.deviceId(), fixture.generation(), tokenVersion, subscriptionRevision,
                new byte[32], java.sql.Timestamp.from(now), java.sql.Timestamp.from(now.plusSeconds(300)),
                claimToken, "clock-test", java.sql.Timestamp.from(now.plusSeconds(45)),
                java.sql.Timestamp.from(now), apnsId, java.sql.Timestamp.from(now), java.sql.Timestamp.from(now));
        var dispatch = new DeliveryJobRepository.Dispatch(jobId, claimToken, "{}", now.plusSeconds(300),
                apnsId, fixture.deviceId(), "development", "fixture", new byte[]{1}, tokenVersion, 1,
                "clock.initial");

        deliveryJobs.deferLocalFailure(dispatch, "clock_integrity_failure");

        assertThat(jdbc.queryForMap("select state,transport_state,attempt_count,apns_reason,claim_token,next_attempt_at "
                + "from delivery_job where job_id=?", dispatch.jobId()))
                .containsEntry("state", "queued")
                .containsEntry("attempt_count", 0)
                .containsEntry("apns_reason", "clock_integrity_failure")
                .containsEntry("transport_state", null)
                .containsEntry("claim_token", null)
                .containsEntry("next_attempt_at", java.sql.Timestamp.from(now));
    }

    @Test
    void clockFailureImmediatelyBeforeNetworkRemovesUnsentAttemptAndRequeuesAtomically() {
        ActiveFixture fixture = activeInstallation("d");
        var event = eventPublisher.publish(normalized("source-clock-send", "semantic-clock-send"));
        Instant now = clock.instant();
        var claim = deliveryJobs.claim("clock-send", now, Duration.ofSeconds(45)).orElseThrow();
        var dispatch = deliveryJobs.beginDispatch(claim, now).orElseThrow();
        assertThat(deliveryJobs.commitStreamStart(dispatch, now)).isTrue();
        var attempt = deliveryJobs.startAttempt(dispatch, dispatch.apnsId(), 1, now, Duration.ofSeconds(45));

        transactions.executeWithoutResult(status ->
                deliveryJobs.deferBeforeTransport(dispatch, attempt, "clock_integrity_failure"));

        assertThat(jdbc.queryForMap("select state,transport_state,attempt_count,apns_reason,claim_token "
                + "from delivery_job where job_id=?", dispatch.jobId()))
                .containsEntry("state", "queued")
                .containsEntry("transport_state", null)
                .containsEntry("attempt_count", 0)
                .containsEntry("apns_reason", "clock_integrity_failure")
                .containsEntry("claim_token", null);
        assertThat(jdbc.queryForObject("select count(*) from delivery_attempt where job_id=?", Integer.class,
                dispatch.jobId())).isZero();
        jdbc.update("delete from delivery_job where event_id=? and device_id=?", event.eventId(), fixture.deviceId());
    }

    @Test
    void recoveryRequeuesAnExplicitExpiredProviderTokenRejectionBeforeRefreshRetry() {
        ActiveFixture fixture = activeInstallation("8");
        var event = eventPublisher.publish(normalized("source-expired-jwt", "semantic-expired-jwt"));
        Instant now = clock.instant();
        UUID jobId = jdbc.queryForObject("select job_id from delivery_job where event_id=? and device_id=?",
                UUID.class, event.eventId(), fixture.deviceId());
        UUID claimToken = UUID.randomUUID();
        UUID apnsId = UUID.randomUUID();
        jdbc.update("""
                update delivery_job set state='dispatching',transport_state='streamStartCommitted',
                  claim_token=?,claimed_by='expired-jwt',leased_until=?,dispatch_started_at=?,apns_id=?,
                  attempt_count=1,updated_at=? where job_id=?
                """, claimToken, java.sql.Timestamp.from(now.plusSeconds(1)), java.sql.Timestamp.from(now),
                apnsId, java.sql.Timestamp.from(now), jobId);
        long tokenVersion = jdbc.queryForObject("select token_version from device_installation where device_id=?",
                Long.class, fixture.deviceId());
        var dispatch = new DeliveryJobRepository.Dispatch(jobId, claimToken, "{}", now.plusSeconds(300),
                apnsId, fixture.deviceId(), "development", "fixture", new byte[]{1}, tokenVersion, 1,
                "expired-jwt.initial");
        UUID responseId = UUID.randomUUID();
        var attempt = deliveryJobs.startAttempt(dispatch, dispatch.apnsId(), 21, now, Duration.ofSeconds(45));
        deliveryJobs.completeAttemptResponse(attempt, 403, "ExpiredProviderToken", responseId,
                now.plusMillis(1));

        deliveryJobs.recover(now.plusSeconds(2));

        assertThat(jdbc.queryForObject("select state from delivery_job where job_id=?", String.class,
                dispatch.jobId())).isEqualTo("dispatching");
        deliveryJobs.recover(now.plusSeconds(46));

        assertThat(jdbc.queryForMap("select state,transport_state,apns_status,apns_reason,apns_response_id "
                + "from delivery_job where job_id=?", dispatch.jobId()))
                .containsEntry("state", "queued")
                .containsEntry("transport_state", "responseReceived")
                .containsEntry("apns_status", 403)
                .containsEntry("apns_reason", "ExpiredProviderToken")
                .containsEntry("apns_response_id", responseId);
        assertThat(jdbc.queryForObject("select count(*) from delivery_attempt where job_id=?", Integer.class,
                dispatch.jobId())).isEqualTo(1);
    }

    @Test
    void lateExpiredProviderTokenResponseResumesDispatchBeforeTheJwtRetry() {
        ActiveFixture fixture = activeInstallation("b");
        var event = eventPublisher.publish(normalized("source-late-expired-jwt", "semantic-late-expired-jwt"));
        Instant now = clock.instant();
        UUID jobId = jdbc.queryForObject("select job_id from delivery_job where event_id=? and device_id=?",
                UUID.class, event.eventId(), fixture.deviceId());
        UUID claimToken = UUID.randomUUID();
        UUID apnsId = UUID.randomUUID();
        jdbc.update("""
                update delivery_job set state='dispatching',transport_state='streamStartCommitted',
                  claim_token=?,claimed_by='late-expired-jwt',leased_until=?,dispatch_started_at=?,apns_id=?,
                  attempt_count=1,updated_at=? where job_id=?
                """, claimToken, java.sql.Timestamp.from(now.plusSeconds(1)), java.sql.Timestamp.from(now),
                apnsId, java.sql.Timestamp.from(now), jobId);
        long tokenVersion = jdbc.queryForObject("select token_version from device_installation where device_id=?",
                Long.class, fixture.deviceId());
        var dispatch = new DeliveryJobRepository.Dispatch(jobId, claimToken, "{}", now.plusSeconds(300),
                apnsId, fixture.deviceId(), "development", "fixture", new byte[]{1}, tokenVersion, 1,
                "late-expired-jwt.initial");
        var firstAttempt = deliveryJobs.startAttempt(dispatch, apnsId, 30, now, Duration.ofSeconds(1));

        deliveryJobs.recover(now.plusSeconds(2));
        assertThat(jdbc.queryForObject("select state from delivery_job where job_id=?", String.class, jobId))
                .isEqualTo("deliveryOutcomeUnknown");

        UUID responseId = UUID.randomUUID();
        transactions.executeWithoutResult(status -> deliveryJobs.recordRejectedAttemptAndContinue(
                dispatch, firstAttempt, 403, "ExpiredProviderToken", responseId, now.plusSeconds(3),
                Duration.ofSeconds(45)));

        assertThat(jdbc.queryForObject("select state from delivery_job where job_id=?", String.class, jobId))
                .isEqualTo("dispatching");
        assertThat(jdbc.queryForObject("select leased_until from delivery_job where job_id=?",
                java.sql.Timestamp.class, jobId).toInstant().toEpochMilli())
                .isEqualTo(now.plusSeconds(48).toEpochMilli());
        assertThat(jdbc.queryForMap("select outcome,http_status,apns_reason,response_apns_id "
                + "from delivery_attempt where attempt_id=?", firstAttempt.attemptId()))
                .containsEntry("outcome", "responseReceived")
                .containsEntry("http_status", 403)
                .containsEntry("apns_reason", "ExpiredProviderToken")
                .containsEntry("response_apns_id", responseId);

        var retryAttempt = deliveryJobs.startAttempt(dispatch, apnsId, 31, now.plusSeconds(4),
                Duration.ofSeconds(45));
        assertThat(retryAttempt.attemptSequence()).isEqualTo(2);
    }

    @Test
    void lateKnownResponseAtomicallyReconcilesARecoveryUnknownJob() {
        ActiveFixture fixture = activeInstallation("a");
        var event = eventPublisher.publish(normalized("source-late-response", "semantic-late-response"));
        Instant now = clock.instant();
        UUID jobId = jdbc.queryForObject("select job_id from delivery_job where event_id=? and device_id=?",
                UUID.class, event.eventId(), fixture.deviceId());
        UUID claimToken = UUID.randomUUID();
        UUID apnsId = UUID.randomUUID();
        jdbc.update("""
                update delivery_job set state='dispatching',transport_state='streamStartCommitted',
                  claim_token=?,claimed_by='late-response',leased_until=?,dispatch_started_at=?,apns_id=?,
                  attempt_count=1,updated_at=? where job_id=?
                """, claimToken, java.sql.Timestamp.from(now.plusSeconds(1)), java.sql.Timestamp.from(now),
                apnsId, java.sql.Timestamp.from(now), jobId);
        long tokenVersion = jdbc.queryForObject("select token_version from device_installation where device_id=?",
                Long.class, fixture.deviceId());
        var dispatch = new DeliveryJobRepository.Dispatch(jobId, claimToken, "{}", now.plusSeconds(300),
                apnsId, fixture.deviceId(), "development", "fixture", new byte[]{1}, tokenVersion, 1,
                "late-response.initial");
        var attempt = deliveryJobs.startAttempt(dispatch, apnsId, 22, now, Duration.ofSeconds(1));

        deliveryJobs.recover(now.plusSeconds(2));
        assertThat(jdbc.queryForObject("select state from delivery_job where job_id=?", String.class, jobId))
                .isEqualTo("deliveryOutcomeUnknown");

        UUID responseId = UUID.randomUUID();
        transactions.executeWithoutResult(status -> {
            deliveryJobs.lockForFinalization(dispatch, attempt);
            deliveryJobs.completeAttemptResponse(attempt, 503, "ServiceUnavailable", responseId,
                    now.plusSeconds(3));
            deliveryJobs.retry(dispatch, 503, "ServiceUnavailable", responseId, now.plusSeconds(3),
                    Duration.ofMinutes(5));
        });

        assertThat(jdbc.queryForMap("select state,transport_state,apns_status,apns_reason,apns_response_id "
                + "from delivery_job where job_id=?", jobId))
                .containsEntry("state", "queued")
                .containsEntry("transport_state", "responseReceived")
                .containsEntry("apns_status", 503)
                .containsEntry("apns_reason", "ServiceUnavailable")
                .containsEntry("apns_response_id", responseId);
        assertThat(jdbc.queryForObject("select outcome from delivery_attempt where attempt_id=?", String.class,
                attempt.attemptId())).isEqualTo("responseReceived");
    }

    @Test
    void clockPausedKnownResponsePreservesAuditFieldsUntilHealthyReconciliation() {
        ActiveFixture fixture = activeInstallation("e");
        var event = eventPublisher.publish(normalized("source-clock-paused", "semantic-clock-paused"));
        Instant now = clock.instant();
        var claim = deliveryJobs.claim("clock-paused", now, Duration.ofSeconds(45)).orElseThrow();
        var dispatch = deliveryJobs.beginDispatch(claim, now).orElseThrow();
        assertThat(deliveryJobs.commitStreamStart(dispatch, now)).isTrue();
        var attempt = deliveryJobs.startAttempt(dispatch, dispatch.apnsId(), 40, now, Duration.ofSeconds(45));
        UUID responseId = UUID.randomUUID();

        transactions.executeWithoutResult(status -> deliveryJobs.pauseKnownResponse(dispatch, attempt, 429,
                "TooManyRequests", responseId, null, 75L, now.plusSeconds(2)));

        assertThat(jdbc.queryForMap("select state,transport_state,apns_status,apns_reason,apns_response_id,"
                + "paused_retry_after_seconds,leased_until from delivery_job where job_id=?", dispatch.jobId()))
                .containsEntry("state", "dispatching")
                .containsEntry("transport_state", "responseReceivedClockPaused")
                .containsEntry("apns_status", 429)
                .containsEntry("apns_reason", "TooManyRequests")
                .containsEntry("apns_response_id", responseId)
                .containsEntry("paused_retry_after_seconds", 75L)
                .containsEntry("leased_until", java.sql.Timestamp.from(now.plusSeconds(45)));
        assertThat(jdbc.queryForMap("select outcome,http_status,apns_reason,response_apns_id,"
                + "response_timestamp_millis,retry_after_seconds from delivery_attempt where attempt_id=?",
                attempt.attemptId()))
                .containsEntry("outcome", "responseReceived")
                .containsEntry("http_status", 429)
                .containsEntry("apns_reason", "TooManyRequests")
                .containsEntry("response_apns_id", responseId)
                .containsEntry("response_timestamp_millis", null)
                .containsEntry("retry_after_seconds", 75L);

        transactions.executeWithoutResult(status -> {
            var paused = deliveryJobs.lockNextClockPausedResponse().orElseThrow();
            assertThat(paused.dispatch().jobId()).isEqualTo(dispatch.jobId());
            assertThat(paused.retryAfterSeconds()).isEqualTo(75L);
            deliveryJobs.retry(paused.dispatch(), paused.status(), paused.reason(), paused.responseApnsId(),
                    now.plusSeconds(3), Duration.ofSeconds(paused.retryAfterSeconds()));
        });

        assertThat(jdbc.queryForMap("select state,transport_state,next_attempt_at from delivery_job where job_id=?",
                dispatch.jobId()))
                .containsEntry("state", "queued")
                .containsEntry("transport_state", "responseReceived")
                .containsEntry("next_attempt_at", java.sql.Timestamp.from(now.plusSeconds(78)));
        jdbc.update("delete from delivery_job where event_id=? and device_id=?", event.eventId(), fixture.deviceId());
    }

    @Test
    void mismatchedApnsResponseCorrelationIsPersistedForAudit() {
        ActiveFixture fixture = activeInstallation("7");
        Instant now = clock.instant();
        UUID jobId = UUID.randomUUID();
        UUID claimToken = UUID.randomUUID();
        UUID requestApnsId = UUID.randomUUID();
        long tokenVersion = jdbc.queryForObject("select token_version from device_installation where device_id=?",
                Long.class, fixture.deviceId());
        long subscriptionRevision = jdbc.queryForObject(
                "select subscription_revision from disaster_subscription where device_id=?",
                Long.class, fixture.deviceId());
        jdbc.update("""
                INSERT INTO delivery_job(job_id,device_id,installation_generation,token_version,
                  subscription_revision,notification_purpose,collapse_id,payload,payload_hash,state,
                  transport_state,attempt_count,next_attempt_at,expiration_at,claim_token,claimed_by,
                  leased_until,dispatch_started_at,apns_id,created_at,updated_at)
                VALUES(?,?,?,?,?,'initial','audit.initial','{}'::jsonb,?,'dispatching',
                  'streamStartCommitted',1,?,?,?,?,?,?,?, ?,?)
                """, jobId, fixture.deviceId(), fixture.generation(), tokenVersion, subscriptionRevision,
                new byte[32], java.sql.Timestamp.from(now), java.sql.Timestamp.from(now.plusSeconds(300)),
                claimToken, "audit", java.sql.Timestamp.from(now.plusSeconds(45)), java.sql.Timestamp.from(now),
                requestApnsId, java.sql.Timestamp.from(now), java.sql.Timestamp.from(now));
        var dispatch = new DeliveryJobRepository.Dispatch(jobId, claimToken, "{}", now.plusSeconds(300),
                requestApnsId, fixture.deviceId(), "development", "fixture", new byte[]{1}, tokenVersion, 1,
                "audit.initial");
        UUID expiredTokenResponseId = UUID.randomUUID();
        var firstAttempt = deliveryJobs.startAttempt(dispatch, requestApnsId, 10, now, Duration.ofSeconds(45));
        deliveryJobs.completeAttemptResponse(firstAttempt, 403, "ExpiredProviderToken",
                expiredTokenResponseId, now.plusMillis(1));
        UUID mismatchedResponseId = UUID.randomUUID();
        var secondAttempt = deliveryJobs.startAttempt(dispatch, requestApnsId, 11, now.plusMillis(2),
                Duration.ofSeconds(45));
        deliveryJobs.completeAttemptResponse(secondAttempt, 200, null, mismatchedResponseId, now.plusMillis(3));

        deliveryJobs.unknown(dispatch, 200, "apns_id_missing_or_mismatch", mismatchedResponseId, now);

        assertThat(jdbc.queryForObject("select state from delivery_job where job_id=?", String.class,
                dispatch.jobId())).isEqualTo("deliveryOutcomeUnknown");
        assertThat(jdbc.queryForObject("select apns_status from delivery_job where job_id=?", Integer.class,
                dispatch.jobId())).isEqualTo(200);
        assertThat(jdbc.queryForObject("select apns_response_id from delivery_job where job_id=?", UUID.class,
                dispatch.jobId())).isEqualTo(mismatchedResponseId);
        assertThat(jdbc.queryForObject("select count(*) from delivery_attempt where job_id=?", Integer.class,
                dispatch.jobId())).isEqualTo(2);
        assertThat(jdbc.queryForList("""
                select attempt_sequence,http_status,apns_reason,response_apns_id,provider_token_generation
                from delivery_attempt where job_id=? order by attempt_sequence
                """, dispatch.jobId())).satisfiesExactly(
                        first -> {
                            assertThat(first.get("attempt_sequence")).isEqualTo(1);
                            assertThat(first.get("http_status")).isEqualTo(403);
                            assertThat(first.get("apns_reason")).isEqualTo("ExpiredProviderToken");
                            assertThat(first.get("response_apns_id")).isEqualTo(expiredTokenResponseId);
                            assertThat(first.get("provider_token_generation")).isEqualTo(10L);
                        },
                        second -> {
                            assertThat(second.get("attempt_sequence")).isEqualTo(2);
                            assertThat(second.get("http_status")).isEqualTo(200);
                            assertThat(second.get("response_apns_id")).isEqualTo(mismatchedResponseId);
                            assertThat(second.get("provider_token_generation")).isEqualTo(11L);
                        });
    }

    private ActiveFixture activeInstallation(String tokenCharacter) {
        UUID id = UUID.randomUUID();
        InstallationResponse created = installations.register(registration(id, tokenCharacter));
        PrepareResponse prepared = installations.prepare(id, subscription(created.generation()));
        ActivationResponse active = installations.activate(id, new ActivateRequest(created.generation(),
                prepared.activationID(), prepared.subscriptionRevision(), prepared.productPolicyVersion(), Set.of()));
        return new ActiveFixture(id, created.generation(), active.installationRevision());
    }

    private byte[] fill(byte value) {
        byte[] result = new byte[32];
        java.util.Arrays.fill(result, value);
        return result;
    }

    private RegistrationRequest registration(UUID id, String tokenCharacter) {
        return new RegistrationRequest(id, tokenCharacter.repeat(64), "development", "3.1.0",
                "normal", "fixture");
    }

    private SubscriptionRequest subscription(UUID generation) {
        return new SubscriptionRequest(generation, List.of("13"), "4", Set.of(DisasterKind.earthquake),
                true, "v1.development-placeholder");
    }

    private NormalizedEvent normalized(String source, String semantic) {
        byte[] hash = jp.saiyu.sweather.disaster.crypto.CryptoSupport.sha256(
                (source + semantic).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return new NormalizedEvent(semantic, source, "v1.development-placeholder", DisasterKind.earthquake,
                NotificationPurpose.initial, clock.instant(), clock.instant(), "active", "5弱", "地震情報",
                "東京都で震度5弱を観測", "https://www.data.jma.go.jp/developer/xml/", hash,
                List.of(new NormalizedEvent.Region("130000", "13", null, "5弱", null, "fixture-v1")));
    }

    private record ActiveFixture(UUID deviceId, UUID generation, long installationRevision) {}
}
