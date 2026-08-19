package jp.saiyu.sweather.disaster.handoff;

import jp.saiyu.sweather.disaster.crypto.CryptoSupport;
import jp.saiyu.sweather.disaster.domain.DisasterKind;
import jp.saiyu.sweather.disaster.domain.NotificationPurpose;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.springframework.stereotype.Component;

@Component
public final class EventKeyFactory {
    private static final byte[] DOMAIN = "SWEATHER-DISASTER-HANDOFF-V1".getBytes(StandardCharsets.UTF_8);

    public String create(String productPolicyVersion, DisasterKind category,
                         String sourceVersionKey, NotificationPurpose purpose) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes(DOMAIN);
        append(output, productPolicyVersion);
        append(output, category.name());
        append(output, sourceVersionKey);
        append(output, purpose.name());
        return "v1." + CryptoSupport.base64Url(CryptoSupport.sha256(output.toByteArray()));
    }

    private void append(ByteArrayOutputStream output, String value) {
        output.write(0);
        output.writeBytes(value.getBytes(StandardCharsets.UTF_8));
    }
}
