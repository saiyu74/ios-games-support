package jp.saiyu.sweather.disaster.crypto;

import static org.assertj.core.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import org.junit.jupiter.api.Test;

class CryptoSupportTest {
    @Test
    void aesGcmRoundTripAndAadAuthentication() {
        byte[] key = new byte[32];
        byte[] aad = "installation-binding".getBytes(StandardCharsets.UTF_8);
        byte[] clear = "secret-token".getBytes(StandardCharsets.UTF_8);
        byte[] encrypted = CryptoSupport.encryptAesGcm(key, clear, aad, new SecureRandom());

        assertThat(CryptoSupport.decryptAesGcm(key, encrypted, aad)).isEqualTo(clear);
        assertThatThrownBy(() -> CryptoSupport.decryptAesGcm(key, encrypted, "other".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void keyMustBeExactly256Bits() {
        assertThatThrownBy(() -> CryptoSupport.decodeKey("AQ==", "test"))
                .isInstanceOf(IllegalStateException.class);
    }
}
