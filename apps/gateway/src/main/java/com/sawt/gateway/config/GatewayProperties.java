package com.sawt.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for Sawt API Gateway under {@code sawt.gateway}.
 */
@ConfigurationProperties(prefix = "sawt.gateway")
public record GatewayProperties(
        String sharedSecret,
        boolean trustForwardedFor,
        String jwtIssuer,
        String jwtAudience,
        String jwksUri,
        boolean revocationEnabled,
        long syncMaxBytes
) {
    public GatewayProperties {
        if (sharedSecret == null) {
            sharedSecret = "";
        }
        if (jwtIssuer == null || jwtIssuer.isBlank()) {
            jwtIssuer = "sawt-api";
        }
        if (jwtAudience == null || jwtAudience.isBlank()) {
            jwtAudience = "sawt-clients";
        }
        if (jwksUri == null || jwksUri.isBlank()) {
            jwksUri = "http://api:8080/.well-known/jwks.json";
        }
        if (syncMaxBytes <= 0) {
            syncMaxBytes = 262_144L; // 256 KB
        }
    }
}
