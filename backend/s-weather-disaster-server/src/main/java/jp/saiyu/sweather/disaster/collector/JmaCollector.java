package jp.saiyu.sweather.disaster.collector;

import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import jp.saiyu.sweather.disaster.config.StartupReadiness;
import jp.saiyu.sweather.disaster.config.ClockIntegrityGuard;
import jp.saiyu.sweather.disaster.persistence.RawBulletinRepository;
import jp.saiyu.sweather.disaster.persistence.CategoryHaltRepository;
import jp.saiyu.sweather.disaster.domain.DisasterKind;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import jp.saiyu.sweather.disaster.persistence.DbTime;
import jp.saiyu.sweather.disaster.normalizer.EventPublisher;
import jp.saiyu.sweather.disaster.normalizer.EventContentInvariantViolation;
import jp.saiyu.sweather.disaster.normalizer.JmaBulletinNormalizer;

@Component
public final class JmaCollector {
    private static final Logger log = LoggerFactory.getLogger(JmaCollector.class);
    private static final String ALLOWED_HOST = "www.data.jma.go.jp";
    private static final String ALLOWED_PREFIX = "/developer/xml/";
    private static final List<String> FEEDS = List.of("extra", "eqvol", "regular");
    private static final List<String> LONG_FEEDS = List.of("extra_l", "eqvol_l", "regular_l");
    private final SWeatherProperties properties;
    private final HttpClient http;
    private final JdbcClient jdbc;
    private final DataSource dataSource;
    private final RawBulletinRepository bulletins;
    private final Executor collectorExecutor;
    private final ClockIntegrityGuard clockIntegrity;
    private final ObjectProvider<JmaBulletinNormalizer> normalizerProvider;
    private final EventPublisher eventPublisher;
    private final CategoryHaltRepository categoryHalts;
    private final TransactionTemplate transactions;
    private final StartupReadiness startupReadiness;
    private final Map<String, AtomicBoolean> running = new ConcurrentHashMap<>();
    private final AtomicBoolean auditRunning = new AtomicBoolean();

    public JmaCollector(SWeatherProperties properties, @Qualifier("jmaHttpClient") HttpClient externalHttpClient, JdbcClient jdbc,
                        DataSource dataSource, RawBulletinRepository bulletins,
                        @Qualifier("collectorExecutor") Executor collectorExecutor,
                        ClockIntegrityGuard clockIntegrity,
                        ObjectProvider<JmaBulletinNormalizer> normalizerProvider,
                        EventPublisher eventPublisher, CategoryHaltRepository categoryHalts,
                        TransactionTemplate transactions, StartupReadiness startupReadiness) {
        this.properties = properties;
        this.http = externalHttpClient;
        this.jdbc = jdbc;
        this.dataSource = dataSource;
        this.bulletins = bulletins;
        this.collectorExecutor = collectorExecutor;
        this.clockIntegrity = clockIntegrity;
        this.normalizerProvider = normalizerProvider;
        this.eventPublisher = eventPublisher;
        this.categoryHalts = categoryHalts;
        this.transactions = transactions;
        this.startupReadiness = startupReadiness;
        java.util.stream.Stream.concat(FEEDS.stream(), LONG_FEEDS.stream())
                .forEach(feed -> running.put(feed, new AtomicBoolean()));
    }

    @Scheduled(fixedRateString = "${sweather.collector.fixed-rate:60s}")
    public void tick() {
        if (!startupReadiness.isReady() || !properties.collector().enabled()
                || !clockIntegrity.isHealthy()) return;
        dispatch(FEEDS);
    }

    @Scheduled(fixedDelayString = "${sweather.collector.long-feed-delay:1h}",
            initialDelayString = "${sweather.collector.long-feed-initial-delay:10s}")
    public void longFeedTick() {
        if (!startupReadiness.isReady() || !properties.collector().enabled()
                || !clockIntegrity.isHealthy()) return;
        dispatch(LONG_FEEDS);
    }

    @Scheduled(fixedDelayString = "${sweather.collector.audit-delay:6h}",
            initialDelayString = "${sweather.collector.audit-initial-delay:15m}")
    public void auditTick() {
        if (!startupReadiness.isReady() || !properties.collector().enabled()
                || !clockIntegrity.isHealthy()
                || !auditRunning.compareAndSet(false, true)) return;
        try {
            collectorExecutor.execute(() -> {
                try { auditStoredBulletins(); }
                finally { auditRunning.set(false); }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            auditRunning.set(false);
            log.warn("JMA audit executor overloaded");
        }
    }

    private void dispatch(List<String> feeds) {
        for (String feed : feeds) {
            AtomicBoolean flag = running.get(feed);
            if (flag.compareAndSet(false, true)) {
                try {
                    collectorExecutor.execute(() -> collect(feed, flag));
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    flag.set(false);
                    log.warn("JMA collector executor overloaded feed={}", feed);
                }
            } else {
                log.info("JMA collector coalesced feed={}", feed);
            }
        }
    }

    private void collect(String feedId, AtomicBoolean flag) {
        long lockKey = 0x5357454100000000L ^ feedId.hashCode();
        try {
            clockIntegrity.checkedInstant();
        } catch (ClockIntegrityGuard.ClockIntegrityException invalidClock) {
            flag.set(false);
            return;
        }
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(true);
            if (!tryLock(connection, lockKey)) return;
            try {
                FeedState state = feedState(feedId);
                FeedHeaders headers = fetchFeed(feedId, state.url(), state.etag(), state.lastModified());
                success(feedId, headers.etag(), headers.lastModified());
            } finally {
                unlock(connection, lockKey);
            }
        } catch (ClockIntegrityGuard.ClockIntegrityException invalidClock) {
            log.error("JMA collector paused because server clock integrity failed feed={}", feedId);
        } catch (Exception e) {
            jdbc.sql("""
                    UPDATE feed_state SET last_attempt_at=:now,consecutive_failures=consecutive_failures+1,updated_at=:now
                    WHERE feed_id=:feed
                    """).param("now", DbTime.utc(clockIntegrity.checkedInstant())).param("feed", feedId).update();
            log.warn("JMA collector failed feed={} type={}", feedId, e.getClass().getSimpleName());
        } finally {
            flag.set(false);
        }
    }

    FeedHeaders fetchFeed(String feedId, String url, String etag, String lastModified) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(allowedUri(url))
                .GET().timeout(properties.collector().requestTimeout())
                .header("Accept", "application/atom+xml, application/xml;q=0.9")
                .header("User-Agent", "SWeatherDisasterServer/0.1 (+https://saiyu74.github.io/ios-games-support/)");
        if (etag != null) builder.header("If-None-Match", etag);
        if (lastModified != null) builder.header("If-Modified-Since", lastModified);
        clockIntegrity.checkedInstant();
        HttpResponse<byte[]> response = http.send(builder.build(),
                new BoundedBodyHandler(properties.collector().maxFeedBytes()));
        if (response.statusCode() == 304) return new FeedHeaders(etag, lastModified);
        if (response.statusCode() != 200) throw new IllegalStateException("JMA feed HTTP " + response.statusCode());
        requireXmlContentType(response);
        for (SafeXml.AtomEntry entry : SafeXml.atomEntries(response.body())) {
            try {
                fetchBulletin(feedId, entry);
            } catch (ClockIntegrityGuard.ClockIntegrityException invalidClock) {
                throw invalidClock;
            } catch (Exception e) {
                log.warn("JMA bulletin skipped feed={} entryHash={} type={}", feedId,
                        jp.saiyu.sweather.disaster.crypto.CryptoSupport.sha256Base64Url(entry.id()).substring(0, 12),
                        e.getClass().getSimpleName());
            }
        }
        return new FeedHeaders(response.headers().firstValue("ETag").orElse(null),
                response.headers().firstValue("Last-Modified").orElse(null));
    }

    private void fetchBulletin(String feedId, SafeXml.AtomEntry entry) throws Exception {
        if (bulletins.alreadyStored(entry.id(), entry.updated())) return;
        URI uri = allowedUri(entry.href());
        HttpRequest request = HttpRequest.newBuilder(uri).GET().timeout(properties.collector().requestTimeout())
                .header("Accept", "application/xml,text/xml").build();
        clockIntegrity.checkedInstant();
        HttpResponse<byte[]> response = http.send(request,
                new BoundedBodyHandler(properties.collector().maxBulletinBytes()));
        if (response.statusCode() != 200) throw new IllegalStateException("JMA bulletin HTTP " + response.statusCode());
        requireXmlContentType(response);
        processBulletin(feedId, entry.id(), entry.updated(), uri, response);
    }

    void processBulletin(String feedId, String entryId, String sourceUpdated, URI uri,
                         HttpResponse<byte[]> response) {
        byte[] received = response.body();
        SafeXml.BulletinMetadata metadata = SafeXml.bulletinMetadata(received);
        // Product Policy/region fixtures are not silently guessed. Unknown real bulletins remain auditable and fail closed.
        JmaBulletinNormalizer normalizer = normalizerProvider.getIfAvailable();
        boolean invariantViolation = Boolean.TRUE.equals(transactions.execute(status -> {
            boolean violation = bulletins.storeQuarantined(entryId, sourceUpdated, uri.toString(), feedId,
                    response.statusCode(), response.headers().firstValue("Content-Type").orElse(null),
                    response.headers().firstValue("ETag").orElse(null),
                    response.headers().firstValue("Last-Modified").orElse(null), received, metadata,
                    properties.productPolicy().currentVersion(), clockIntegrity.checkedInstant());
            if (!violation) return false;
            bulletins.quarantineEntry(entryId);
            Set<DisasterKind> categories;
            try {
                if (normalizer == null || !normalizer.isProductionReady()) {
                    throw new IllegalStateException("JMA bulletin normalizer is unavailable");
                }
                var classification = normalizer.normalize(received, metadata, uri.toString(),
                        properties.productPolicy().currentVersion());
                categories = classification.affectedCategories().isEmpty()
                        ? Set.of(DisasterKind.values()) : classification.affectedCategories();
            } catch (RuntimeException unsafeClassification) {
                categories = Set.of(DisasterKind.values());
            }
            categoryHalts.halt(categories, "content_invariant_violation", entryId,
                    clockIntegrity.checkedInstant());
            return true;
        }));
        if (invariantViolation) {
            log.error("JMA content invariant violation feed={} entryHash={}", feedId,
                    jp.saiyu.sweather.disaster.crypto.CryptoSupport.sha256Base64Url(entryId).substring(0, 12));
            return;
        }
        if (normalizer == null || !normalizer.isProductionReady()) {
            throw new IllegalStateException("JMA bulletin normalizer is unavailable");
        }
        byte[] verified = bulletins.verifiedOriginal(entryId,
                jp.saiyu.sweather.disaster.crypto.CryptoSupport.sha256(received));
        SafeXml.BulletinMetadata verifiedMetadata = SafeXml.bulletinMetadata(verified);
        JmaBulletinNormalizer.Result normalized = normalizer.normalize(verified, verifiedMetadata, uri.toString(),
                properties.productPolicy().currentVersion());
        if (normalized.disposition() == JmaBulletinNormalizer.Disposition.quarantined) return;
        for (var event : normalized.events()) {
            if (!properties.productPolicy().currentVersion().equals(event.productPolicyVersion())) {
                throw new IllegalStateException("Normalizer returned an event for another Product Policy");
            }
            try {
                clockIntegrity.checkedInstant();
                eventPublisher.publish(event);
            } catch (EventContentInvariantViolation violation) {
                transactions.executeWithoutResult(status -> {
                    bulletins.quarantineEntry(entryId);
                    categoryHalts.halt(normalized.affectedCategories(), "content_invariant_violation",
                            entryId, clockIntegrity.checkedInstant());
                });
                log.error("JMA event content invariant violation feed={} entryHash={}", feedId,
                        jp.saiyu.sweather.disaster.crypto.CryptoSupport.sha256Base64Url(entryId).substring(0, 12));
                return;
            }
        }
        bulletins.markDisposition(entryId, verified, normalized.disposition());
    }

    private void auditStoredBulletins() {
        Instant now = clockIntegrity.checkedInstant();
        for (var target : bulletins.dueAudits(now, properties.collector().auditDelay(),
                properties.collector().auditBatchSize())) {
            try { auditOne(target, now); }
            catch (ClockIntegrityGuard.ClockIntegrityException invalidClock) {
                throw invalidClock;
            } catch (Exception e) {
                // Record the attempt so a permanently failing URL cannot starve the remaining audit batch.
                bulletins.touchAudit(target, now, null, null);
                log.warn("JMA bulletin audit failed entryHash={} type={}",
                        jp.saiyu.sweather.disaster.crypto.CryptoSupport.sha256Base64Url(target.sourceEntryId())
                                .substring(0, 12), e.getClass().getSimpleName());
            }
        }
    }

    private void auditOne(RawBulletinRepository.AuditTarget target, Instant now) throws Exception {
        URI uri = allowedUri(target.sourceUrl());
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri).GET().timeout(properties.collector().requestTimeout())
                .header("Accept", "application/xml,text/xml");
        if (target.etag() != null) builder.header("If-None-Match", target.etag());
        if (target.lastModified() != null) builder.header("If-Modified-Since", target.lastModified());
        clockIntegrity.checkedInstant();
        HttpResponse<byte[]> response = http.send(builder.build(),
                new BoundedBodyHandler(properties.collector().maxBulletinBytes()));
        if (response.statusCode() == 304) {
            bulletins.touchAudit(target, now, response.headers().firstValue("ETag").orElse(null),
                    response.headers().firstValue("Last-Modified").orElse(null));
            return;
        }
        if (response.statusCode() != 200) throw new IllegalStateException("JMA audit HTTP " + response.statusCode());
        requireXmlContentType(response);
        processBulletin(target.feedId(), target.sourceEntryId(), target.sourceUpdated(), uri, response);
    }

    private URI allowedUri(String value) {
        URI uri = URI.create(value);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !ALLOWED_HOST.equalsIgnoreCase(uri.getHost())
                || uri.getRawUserInfo() != null || uri.getPort() != -1 || !uri.getPath().startsWith(ALLOWED_PREFIX)) {
            throw new IllegalArgumentException("JMA URL is not allowed");
        }
        return uri;
    }

    private void requireXmlContentType(HttpResponse<?> response) {
        String value = response.headers().firstValue("Content-Type").orElse("").toLowerCase(java.util.Locale.ROOT);
        if (!(value.contains("xml") || value.contains("atom"))) throw new IllegalArgumentException("Not XML");
    }

    private boolean tryLock(Connection connection, long key) throws Exception {
        try (var statement = connection.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
            statement.setLong(1, key);
            try (var rs = statement.executeQuery()) { return rs.next() && rs.getBoolean(1); }
        }
    }

    private void unlock(Connection connection, long key) throws Exception {
        try (var statement = connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
            statement.setLong(1, key);
            try (var rs = statement.executeQuery()) {
                if (!rs.next() || !rs.getBoolean(1)) throw new IllegalStateException("JMA lock was not held");
            }
        }
    }

    private FeedState feedState(String feedId) {
        return jdbc.sql("SELECT feed_url,etag,last_modified FROM feed_state WHERE feed_id=:feed")
                .param("feed", feedId).query((rs, row) -> new FeedState(rs.getString(1), rs.getString(2), rs.getString(3))).single();
    }

    private void success(String feedId, String etag, String lastModified) {
        Instant now = clockIntegrity.checkedInstant();
        jdbc.sql("""
                UPDATE feed_state SET etag=:etag,last_modified=:lastModified,last_attempt_at=:now,
                  last_success_at=:now,consecutive_failures=0,updated_at=:now WHERE feed_id=:feed
                """).param("etag", etag, java.sql.Types.VARCHAR)
                .param("lastModified", lastModified, java.sql.Types.VARCHAR)
                .param("now", DbTime.utc(now)).param("feed", feedId).update();
    }

    private record FeedState(String url, String etag, String lastModified) {}
    record FeedHeaders(String etag, String lastModified) {}
}
