package com.sawt.common.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;

class Argon2PasswordEncoderTest {

    private final PasswordEncoder encoder = new PasswordEncoderConfig().passwordEncoder();

    @Test
    @DisplayName("Should generate valid Argon2id hash starting with $argon2id$")
    void shouldGenerateValidArgon2idHash() {
        String rawPassword = "S3cure-password-123!";
        String encoded = encoder.encode(rawPassword);
        assertThat(encoded).startsWith("$argon2id$");
        assertThat(encoder.matches(rawPassword, encoded)).isTrue();
    }

    @Test
    @DisplayName("Should reject incorrect password")
    void shouldRejectIncorrectPassword() {
        String encoded = encoder.encode("correct-password");

        assertThat(encoder.matches("wrong-password", encoded)).isFalse();
    }

    @Test
    @DisplayName("Should produce different hashes for same password (unique salt)")
    void shouldProduceDifferentHashesDueToSalting() {
        String pass = "same-password";
        String hash1 = encoder.encode(pass);
        String hash2 = encoder.encode(pass);

        assertThat(hash1).isNotEqualTo(hash2);
        assertThat(encoder.matches(pass, hash1)).isTrue();
        assertThat(encoder.matches(pass, hash2)).isTrue();
    }
}
