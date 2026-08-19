package jp.saiyu.sweather.disaster.collector;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import jp.saiyu.sweather.disaster.config.StartupReadiness;
import jp.saiyu.sweather.disaster.config.ClockIntegrityGuard;
import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import jp.saiyu.sweather.disaster.domain.DisasterKind;
import jp.saiyu.sweather.disaster.normalizer.EventPublisher;
import jp.saiyu.sweather.disaster.normalizer.EventContentInvariantViolation;
import jp.saiyu.sweather.disaster.normalizer.JmaBulletinNormalizer;
import jp.saiyu.sweather.disaster.normalizer.NormalizedEvent;
import jp.saiyu.sweather.disaster.domain.NotificationPurpose;
import jp.saiyu.sweather.disaster.persistence.CategoryHaltRepository;
import jp.saiyu.sweather.disaster.persistence.RawBulletinRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;

class JmaCollectorContractTest {
    private static final byte[] XML = """
            <Report><Control><Title>地震情報</Title></Control><Head><EventID>x</EventID>
            <Serial>1</Serial><ReportDateTime>2026-08-19T00:00:00Z</ReportDateTime><InfoType>発表</InfoType>
            </Head></Report>
            """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private final RawBulletinRepository bulletins = mock(RawBulletinRepository.class);
    private final JmaBulletinNormalizer normalizer = mock(JmaBulletinNormalizer.class);
    private final EventPublisher publisher = mock(EventPublisher.class);
    private final CategoryHaltRepository halts = mock(CategoryHaltRepository.class);
    private final HttpClient http = mock(HttpClient.class);
    private final ClockIntegrityGuard clockIntegrity = mock(ClockIntegrityGuard.class);
    private JmaCollector collector;
    private final StartupReadiness startupReadiness = new StartupReadiness();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        var properties = new SWeatherProperties(null,
                new SWeatherProperties.ProductPolicy("v1", List.of("v1"), "1.0"),
                new SWeatherProperties.Collector(true, Duration.ofMinutes(1), Duration.ofSeconds(2),
                        Duration.ofSeconds(5), 100_000, 100_000, Duration.ofHours(6), 25), null);
        ObjectProvider<JmaBulletinNormalizer> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(normalizer);
        when(normalizer.isProductionReady()).thenReturn(true);
        TransactionTemplate transactions = mock(TransactionTemplate.class);
        when(transactions.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        doAnswer(invocation -> {
            java.util.function.Consumer<TransactionStatus> callback = invocation.getArgument(0);
            callback.accept(mock(TransactionStatus.class));
            return null;
        }).when(transactions).executeWithoutResult(any());
        when(clockIntegrity.isHealthy()).thenReturn(true);
        when(clockIntegrity.checkedInstant()).thenReturn(Instant.parse("2026-08-19T00:00:00Z"));
        collector = new JmaCollector(properties, http, mock(JdbcClient.class),
                mock(DataSource.class), bulletins, Runnable::run,
                clockIntegrity, provider, publisher, halts,
                transactions, startupReadiness);
    }

    @Test
    void clockFailurePreventsScheduledCollectionAndAudit() {
        startupReadiness.onApplicationReady();
        when(clockIntegrity.isHealthy()).thenReturn(false);

        collector.tick();
        collector.longFeedTick();
        collector.auditTick();

        verifyNoInteractions(http, bulletins);
    }

    @Test
    void clockFailureImmediatelyBeforeFeedRequestPreventsNetworkCall() {
        when(clockIntegrity.checkedInstant())
                .thenThrow(new ClockIntegrityGuard.ClockIntegrityException("clock failure"));

        assertThatThrownBy(() -> collector.fetchFeed("eqvol",
                "https://www.data.jma.go.jp/developer/xml/feed.xml", null, null))
                .isInstanceOf(ClockIntegrityGuard.ClockIntegrityException.class);

        verifyNoInteractions(http, bulletins);
    }

    @Test
    void feedHttpFailureForOneEntryDoesNotStarveFollowingEntry() throws Exception {
        byte[] feed = """
                <feed xmlns="http://www.w3.org/2005/Atom">
                  <entry><id>bad</id><updated>u1</updated><link href="https://www.data.jma.go.jp/developer/xml/bad.xml"/></entry>
                  <entry><id>good</id><updated>u2</updated><link href="https://www.data.jma.go.jp/developer/xml/good.xml"/></entry>
                </feed>
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        doAnswer(invocation -> {
            java.net.http.HttpRequest request = invocation.getArgument(0);
            if (request.uri().getPath().endsWith("feed.xml")) return response(200, feed, "application/atom+xml");
            if (request.uri().getPath().endsWith("bad.xml")) return response(500, new byte[0], "application/xml");
            return response(200, XML, "application/xml");
        }).when(http).send(any(), any());
        when(bulletins.alreadyStored(anyString(), any())).thenReturn(false);
        when(bulletins.storeQuarantined(eq("good"), any(), anyString(), anyString(), eq(200), any(), any(), any(),
                same(XML), any(), eq("v1"), any())).thenReturn(false);
        when(bulletins.verifiedOriginal("good", CryptoSupport.sha256(XML))).thenReturn(XML);
        when(normalizer.normalize(same(XML), any(), anyString(), eq("v1")))
                .thenReturn(new JmaBulletinNormalizer.Result(JmaBulletinNormalizer.Disposition.ignored,
                        List.of(), Set.of(DisasterKind.earthquake)));

        collector.fetchFeed("eqvol", "https://www.data.jma.go.jp/developer/xml/feed.xml", null, null);

        verify(bulletins).storeQuarantined(eq("good"), any(), anyString(), eq("eqvol"), eq(200), any(), any(), any(),
                same(XML), any(), eq("v1"), any());
        verify(bulletins, never()).storeQuarantined(eq("bad"), any(), anyString(), anyString(), anyInt(), any(), any(),
                any(), any(), any(), anyString(), any());
    }

    @Test
    void scheduledCollectionRemainsBlockedUntilApplicationIsReady() {
        collector.tick();
        collector.longFeedTick();
        collector.auditTick();

        verifyNoInteractions(http, bulletins);
    }

    @Test
    void feed304PreservesConditionalHeadersWithoutParsingBody() throws Exception {
        doAnswer(invocation -> response(304, new byte[0], "application/atom+xml"))
                .when(http).send(any(), any());

        JmaCollector.FeedHeaders headers = collector.fetchFeed("eqvol",
                "https://www.data.jma.go.jp/developer/xml/feed.xml", "etag", "last-modified");

        assertThat(headers.etag()).isEqualTo("etag");
        assertThat(headers.lastModified()).isEqualTo("last-modified");
        verifyNoInteractions(bulletins);
    }

    @Test
    void feedRejectsForeignHostAndNonXmlContentType() throws Exception {
        assertThatThrownBy(() -> collector.fetchFeed("eqvol", "https://example.com/developer/xml/feed.xml",
                null, null)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(http);

        doAnswer(invocation -> response(200, "not xml".getBytes(
                java.nio.charset.StandardCharsets.UTF_8), "text/plain"))
                .when(http).send(any(), any());
        assertThatThrownBy(() -> collector.fetchFeed("eqvol",
                "https://www.data.jma.go.jp/developer/xml/feed.xml", null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void normalizesOnlyBytesReadBackAndHashVerifiedFromStorage() {
        HttpResponse<byte[]> response = response(XML);
        when(bulletins.storeQuarantined(anyString(), any(), anyString(), anyString(), eq(200), any(), any(), any(),
                same(XML), any(), eq("v1"), any())).thenReturn(false);
        when(bulletins.verifiedOriginal("entry", CryptoSupport.sha256(XML))).thenReturn(XML);
        when(normalizer.normalize(same(XML), any(), anyString(), eq("v1")))
                .thenReturn(new JmaBulletinNormalizer.Result(JmaBulletinNormalizer.Disposition.ignored,
                        List.of(), Set.of(DisasterKind.earthquake)));

        collector.processBulletin("eqvol", "entry", "updated",
                URI.create("https://www.data.jma.go.jp/developer/xml/fixture.xml"), response);

        verify(bulletins).verifiedOriginal("entry", CryptoSupport.sha256(XML));
        verify(bulletins).markDisposition("entry", XML, JmaBulletinNormalizer.Disposition.ignored);
        verifyNoInteractions(publisher);
    }

    @Test
    void contentInvariantQuarantinesBothVersionsHaltsCategoryAndPublishesNothing() {
        when(bulletins.storeQuarantined(anyString(), any(), anyString(), anyString(), eq(200), any(), any(), any(),
                same(XML), any(), eq("v1"), any())).thenReturn(true);
        when(normalizer.normalize(same(XML), any(), anyString(), eq("v1")))
                .thenReturn(new JmaBulletinNormalizer.Result(JmaBulletinNormalizer.Disposition.ignored,
                        List.of(), Set.of(DisasterKind.earthquake)));

        collector.processBulletin("eqvol", "entry", "updated",
                URI.create("https://www.data.jma.go.jp/developer/xml/fixture.xml"), response(XML));

        verify(bulletins).quarantineEntry("entry");
        verify(halts).halt(eq(Set.of(DisasterKind.earthquake)), eq("content_invariant_violation"),
                eq("entry"), any());
        verify(bulletins, never()).markDisposition(anyString(), any(), any());
        verifyNoInteractions(publisher);
    }

    @Test
    void semanticEventInvariantQuarantinesRawAndHaltsAffectedCategory() {
        NormalizedEvent event = event();
        when(bulletins.storeQuarantined(anyString(), any(), anyString(), anyString(), eq(200), any(), any(), any(),
                same(XML), any(), eq("v1"), any())).thenReturn(false);
        when(bulletins.verifiedOriginal("entry", CryptoSupport.sha256(XML))).thenReturn(XML);
        when(normalizer.normalize(same(XML), any(), anyString(), eq("v1")))
                .thenReturn(new JmaBulletinNormalizer.Result(JmaBulletinNormalizer.Disposition.accepted,
                        List.of(event), Set.of(DisasterKind.earthquake)));
        when(publisher.publish(event)).thenThrow(new EventContentInvariantViolation());

        collector.processBulletin("eqvol", "entry", "updated",
                URI.create("https://www.data.jma.go.jp/developer/xml/fixture.xml"), response(XML));

        verify(bulletins).quarantineEntry("entry");
        verify(halts).halt(eq(Set.of(DisasterKind.earthquake)), eq("content_invariant_violation"),
                eq("entry"), any());
        verify(bulletins, never()).markDisposition(anyString(), any(), any());
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<byte[]> response(byte[] body) {
        return response(200, body, "application/xml");
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<byte[]> response(int status, byte[] body, String contentType) {
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Content-Type", List.of(contentType)),
                (name, value) -> true));
        return response;
    }

    private NormalizedEvent event() {
        return new NormalizedEvent("semantic", "source", "v1", DisasterKind.earthquake,
                NotificationPurpose.initial, Instant.parse("2026-08-19T00:00:00Z"), null, "active", "4",
                "地震情報", "東京都で震度4", "https://www.data.jma.go.jp/developer/xml/fixture.xml",
                CryptoSupport.sha256(XML), List.of(new NormalizedEvent.Region(
                "130000", "13", null, "4", null, "fixture-v1")));
    }
}
