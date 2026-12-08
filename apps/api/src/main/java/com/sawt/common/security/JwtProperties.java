package com.sawt.common.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration properties for JWT issuance and validation under the {@code sawt.jwt} prefix.
 *
 * @param issuer token issuer claim ({@code iss}) embedded in issued access tokens; defaults to {@code sawt-api}
 * @param audience token audience claim ({@code aud}) expected during token validation; defaults to {@code sawt-clients}
 * @param accessTokenTtlSeconds time-to-live for access tokens in seconds; defaults to 900 seconds (15 minutes)
 * @param secret HMAC-SHA256 secret key; must be at least 32 characters (256 bits) to ensure cryptographic strength
 * @param keyId key identifier ({@code kid}) embedded in JWT headers for PowerSync JWK matching; defaults to {@code sawt-hs256-v1}
 */
@ConfigurationProperties(prefix = "sawt.jwt")
public record JwtProperties(
        String issuer,
        String audience,
        long accessTokenTtlSeconds,
        String secret,
        String keyId
) {
    public JwtProperties(String issuer, String audience, long accessTokenTtlSeconds, String secret) {
        this(issuer, audience, accessTokenTtlSeconds, secret, null);
    }

    @ConstructorBinding
    public JwtProperties {
        if (issuer == null || issuer.isBlank()) issuer = "sawt-api";
        if (audience == null || audience.isBlank()) audience = "sawt-clients";
        if (accessTokenTtlSeconds <= 0) accessTokenTtlSeconds = 900;
        if (secret == null || secret.length() < 32) {
            // HS256 requires minimum 256 bits of entropy to prevent brute-force key recovery
            throw new IllegalArgumentException("sawt.jwt.secret must be at least 32 characters (256 bits) for HS256");
        }
        if (keyId == null || keyId.isBlank()) keyId = "sawt-hs256-v1";
    }
}
