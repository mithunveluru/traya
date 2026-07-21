package com.traya.apibff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.traya.security.TokenMint;
import org.junit.jupiter.api.Test;

/** A weak signing key must fail the boot, never silently sign anything. */
class SecurityConfigTest {

    private final SecurityConfig config = new SecurityConfig();

    @Test
    void rejectsSecretsShorterThanTheHs256KeySize() {
        assertThatThrownBy(() -> config.jwtDecoder("too-short"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 bytes");
    }

    @Test
    void acceptsAKeyOfSufficientLength() {
        assertThat(config.jwtDecoder(TokenMint.TEST_SECRET)).isNotNull();
    }
}
