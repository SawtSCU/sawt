package com.sawt.common.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for JWT issuance and validation under the {@code sawt.jwt} prefix.
 *
 * @param issuer token issuer claim ({@code iss}) embedded in issued access tokens; defaults to {@code sawt-api}
 * @param audience token audience claim ({@code aud}) expected during token validation; defaults to {@code sawt-clients}
 * @param accessTokenTtlSeconds time-to-live for access tokens in seconds; defaults to 900 seconds (15 minutes)
 * @param secret HMAC-SHA256 secret key; must be at least 32 characters (256 bits) to ensure cryptographic strength
 */
@ConfigurationProperties(prefix = "sawt.jwt")
public record JwtProperties(
        String issuer,
        String audience,
        long accessTokenTtlSeconds,
        String secret
) {
    public JwtProperties {
        if (issuer == null || issuer.isBlank()) issuer = "sawt-api";
        if (audience == null || audience.isBlank()) audience = "sawt-clients";
        if (accessTokenTtlSeconds <= 0) accessTokenTtlSeconds = 900;
        if (secret == null || secret.length() < 32) {
            // HS256 requires minimum 256 bits of entropy to prevent brute-force key recovery
            throw new IllegalArgumentException("sawt.jwt.secret must be at least 32 characters (256 bits) for HS256");
        }
    }
}
