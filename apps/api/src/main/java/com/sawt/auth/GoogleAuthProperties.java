package com.sawt.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * Configuration properties for mobile-native Google OIDC ID token verification.
 *
 * @param clientIds allowed OAuth 2.0 Client IDs (audience {@code aud} claim)
 * @param jwkSetUri Google JWKS endpoint URI
 * @param allowedIssuers accepted {@code iss} claim values
 */
@ConfigurationProperties(prefix = "sawt.auth.google")
public record GoogleAuthProperties(
        List<String> clientIds,
        String jwkSetUri,
        List<String> allowedIssuers
) {
    public GoogleAuthProperties {
        clientIds = clientIds == null ? List.of() : clientIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .map(String::trim)
                .toList();
        jwkSetUri = (jwkSetUri == null || jwkSetUri.isBlank())
                ? "https://www.googleapis.com/oauth2/v3/certs"
                : jwkSetUri.trim();
        allowedIssuers = (allowedIssuers == null || allowedIssuers.isEmpty())
                ? List.of("https://accounts.google.com", "accounts.google.com")
                : allowedIssuers;
    }
}
