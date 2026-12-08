package com.sawt.common.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * Configuration properties for RS256 JWT issuance, verification, and JWKS publication
 * under the {@code sawt.jwt} prefix.
 *
 * @param issuer                token issuer claim ({@code iss}); defaults to {@code sawt-api}
 * @param audience              token audience claim ({@code aud}); defaults to {@code sawt-clients}
 * @param accessTokenTtlSeconds access token TTL in seconds; defaults to 900 (15 minutes)
 * @param keyId                 optional explicit JWS {@code kid} for the active key; defaults to RFC 7638 thumbprint
 * @param privateKey            active RSA private key in PKCS#8 PEM (inline, base64-encoded PEM, or {@code file:}/{@code classpath:} resource)
 * @param allowEphemeralKey     when {@code true} and {@code privateKey} is blank, generates an in-memory RSA-2048 keypair (dev/test only)
 * @param previousPublicKeys    optional retired RSA public keys (X.509 SPKI PEM) kept active for verification and JWKS during rotation
 */
@ConfigurationProperties(prefix = "sawt.jwt")
public record JwtProperties(
        String issuer,
        String audience,
        long accessTokenTtlSeconds,
        String keyId,
        String privateKey,
        boolean allowEphemeralKey,
        List<PreviousPublicKey> previousPublicKeys
) {
    /**
     * Retired public key entry kept in the JWKS and {@code JwtDecoder} during zero-downtime key rotation.
     *
     * @param keyId     optional explicit JWS {@code kid}; defaults to RFC 7638 thumbprint
     * @param publicKey X.509 SPKI RSA public key (inline PEM, base64-encoded PEM, or {@code file:}/{@code classpath:} resource)
     */
    public record PreviousPublicKey(String keyId, String publicKey) {}

    public JwtProperties {
        if (issuer == null || issuer.isBlank()) issuer = "sawt-api";
        if (audience == null || audience.isBlank()) audience = "sawt-clients";
        if (accessTokenTtlSeconds <= 0) accessTokenTtlSeconds = 900;
        if (keyId != null && keyId.isBlank()) keyId = null;
        if (privateKey != null && privateKey.isBlank()) privateKey = null;
        previousPublicKeys = previousPublicKeys == null ? List.of() : List.copyOf(previousPublicKeys);
        if (privateKey == null && !allowEphemeralKey) {
            throw new IllegalArgumentException(
                    "sawt.jwt.private-key must be configured when sawt.jwt.allow-ephemeral-key is false"
            );
        }
    }
}
