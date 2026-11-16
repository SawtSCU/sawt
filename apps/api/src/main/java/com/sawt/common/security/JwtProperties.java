package com.sawt.common.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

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
            throw new IllegalArgumentException("sawt.jwt.secret must be at least 32 characters (256 bits) for HS256");
        }
    }
}
