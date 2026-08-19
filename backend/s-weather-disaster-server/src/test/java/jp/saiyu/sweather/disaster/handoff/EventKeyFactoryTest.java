package jp.saiyu.sweather.disaster.handoff;

import static org.assertj.core.api.Assertions.*;
import jp.saiyu.sweather.disaster.domain.DisasterKind;
import jp.saiyu.sweather.disaster.domain.NotificationPurpose;
import org.junit.jupiter.api.Test;

class EventKeyFactoryTest {
    @Test
    void isDeterministicDomainSeparatedAndUrlSafe() {
        EventKeyFactory factory = new EventKeyFactory();
        String value = factory.create("policy-sha256", DisasterKind.earthquake, "event:1", NotificationPurpose.initial);
        assertThat(value).matches("v1\\.[A-Za-z0-9_-]{43}");
        assertThat(factory.create("policy-sha256", DisasterKind.earthquake, "event:1", NotificationPurpose.initial))
                .isEqualTo(value);
        assertThat(factory.create("policy-sha256", DisasterKind.earthquake, "event:1", NotificationPurpose.update))
                .isNotEqualTo(value);
    }
}
