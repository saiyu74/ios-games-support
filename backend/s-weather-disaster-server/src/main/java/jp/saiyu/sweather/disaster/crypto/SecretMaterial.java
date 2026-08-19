package jp.saiyu.sweather.disaster.crypto;

import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import org.springframework.stereotype.Component;

@Component
public final class SecretMaterial {
    private final byte[] tokenEncryptionKey;
    private final byte[] tokenHashKey;
    private final byte[] idempotencyKey;
    private final byte[] cursorKey;

    public SecretMaterial(SWeatherProperties properties) {
        var security = properties.security();
        this.tokenEncryptionKey = CryptoSupport.decodeKey(security.tokenEncryptionKeyBase64(), "token encryption key");
        this.tokenHashKey = CryptoSupport.decodeKey(security.tokenHashKeyBase64(), "token hash key");
        this.idempotencyKey = CryptoSupport.decodeKey(security.idempotencyKeyBase64(), "idempotency key");
        this.cursorKey = CryptoSupport.decodeKey(security.cursorKeyBase64(), "cursor key");
    }

    public byte[] tokenEncryptionKey() { return tokenEncryptionKey.clone(); }
    public byte[] tokenHashKey() { return tokenHashKey.clone(); }
    public byte[] idempotencyKey() { return idempotencyKey.clone(); }
    public byte[] cursorKey() { return cursorKey.clone(); }
}
