package com.sawt.common.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private static final String TEST_SECRET = "test-only-super-secret-key-at-least-32-bytes-long!";

    private JwtService jwtService;
    private JwtDecoder jwtDecoder;

    @BeforeEach
    void setup() {
        JwtProperties props = new JwtProperties("sawt-api", "sawt-clients", 900, TEST_SECRET);
        jwtService = new JwtService(props);
        jwtDecoder = jwtService.jwtDecoder();
    }

    @Test
    @DisplayName("Should mint valid HS256 token and successfully decode with expected claims")
    void shouldMintAndDecodeToken() {
        UUID userId = UUID.randomUUID();
        String token = jwtService.issueAccessToken(userId);

        assertThat(token).isNotBlank();

        Jwt jwt = jwtDecoder.decode(token);
        assertThat(jwt.getSubject()).isEqualTo(userId.toString());
        assertThat(jwt.getClaims().get(JwtClaimNames.ISS)).isEqualTo("sawt-api");
        assertThat(jwt.getAudience()).contains("sawt-clients");
        assertThat(jwt.getHeaders()).containsEntry("alg", "HS256");
        assertThat(jwt.getHeaders()).containsEntry("kid", "sawt-hs256-v1");
    }

    @Test
    @DisplayName("Should reject token when signature is altered")
    void shouldRejectTamperedToken() {
        UUID userId = UUID.randomUUID();
        String token = jwtService.issueAccessToken(userId);
        String tampered = token.substring(0, token.length() - 4) + "AAAA";

        assertThatThrownBy(() -> jwtDecoder.decode(tampered))
                .isInstanceOf(JwtException.class);
    }
}
