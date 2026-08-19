package jp.saiyu.sweather.disaster.service;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.security.SecureRandom;
import jp.saiyu.sweather.disaster.config.ClockIntegrityGuard;
import jp.saiyu.sweather.disaster.config.StartupReadiness;
import jp.saiyu.sweather.disaster.persistence.InstallationRepository;
import jp.saiyu.sweather.disaster.persistence.RawBulletinRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

class RetentionServiceTest {
    @Test
    void clockFailurePreventsEveryExpiryAndDeletion() {
        InstallationRepository installations = mock(InstallationRepository.class);
        JdbcClient jdbc = mock(JdbcClient.class);
        TransactionTemplate transactions = mock(TransactionTemplate.class);
        RawBulletinRepository bulletins = mock(RawBulletinRepository.class);
        ClockIntegrityGuard clockIntegrity = mock(ClockIntegrityGuard.class);
        when(clockIntegrity.checkedInstant())
                .thenThrow(new ClockIntegrityGuard.ClockIntegrityException("clock failure"));
        StartupReadiness readiness = new StartupReadiness();
        readiness.onApplicationReady();
        RetentionService service = new RetentionService(installations, jdbc, transactions, clockIntegrity,
                new SecureRandom(), bulletins, readiness);

        service.cleanup();

        verifyNoInteractions(installations, jdbc, transactions, bulletins);
    }
}
