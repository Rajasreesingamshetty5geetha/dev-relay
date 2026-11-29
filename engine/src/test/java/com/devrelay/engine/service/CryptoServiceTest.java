package com.devrelay.engine.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.devrelay.engine.config.DevRelayProperties;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class CryptoServiceTest {

    private static CryptoService crypto(String key) {
        return new CryptoService(new DevRelayProperties("k", "http://x", null, new DevRelayProperties.Crypto(key),
                null, null, null, null, null));
    }

    private final CryptoService crypto = crypto(Base64.getEncoder().encodeToString(new byte[32]));

    @Test
    void encryptsAndDecryptsWithFreshIvs() {
        String a = crypto.encrypt("top secret");
        String b = crypto.encrypt("top secret");
        assertThat(a).isNotEqualTo(b).doesNotContain("top secret");
        assertThat(crypto.decrypt(a)).isEqualTo("top secret");
        assertThat(crypto.decrypt(b)).isEqualTo("top secret");
    }

    @Test
    void tamperedCiphertextIsRejected() {
        byte[] raw = Base64.getDecoder().decode(crypto.encrypt("value"));
        raw[raw.length - 1] ^= 1;
        String tampered = Base64.getEncoder().encodeToString(raw);
        assertThatThrownBy(() -> crypto.decrypt(tampered)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void keyMustBe32Bytes() {
        assertThatThrownBy(() -> crypto(Base64.getEncoder().encodeToString(new byte[16])))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> crypto(null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void verifiesSignatures() {
        byte[] body = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        String hex = crypto.hmacSha256Hex("secret", body);
        assertThat(crypto.verifySignature("secret", body, "sha256=" + hex)).isTrue();
        assertThat(crypto.verifySignature("secret", body, "sha256=" + hex.toUpperCase())).isTrue();
        assertThat(crypto.verifySignature("other", body, "sha256=" + hex)).isFalse();
        assertThat(crypto.verifySignature("secret", "{\"a\":2}".getBytes(StandardCharsets.UTF_8), "sha256=" + hex)).isFalse();
        assertThat(crypto.verifySignature("secret", body, hex)).isFalse();
        assertThat(crypto.verifySignature("secret", body, null)).isFalse();
    }
}
