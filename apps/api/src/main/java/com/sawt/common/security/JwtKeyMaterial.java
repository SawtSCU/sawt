package com.sawt.common.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Holds resolved RSA signing and verification key material for {@link JwtService}.
 * <p>
 * Derives the active public key mathematically from the PKCS#8 {@link RSAPrivateCrtKey}
 * so keypairs can never drift out of sync, assigns RFC 7638 SHA-256 thumbprint {@code kid}s
 * when none are explicitly configured, and merges any retired public keys into the published {@link JWKSet}.
 */
@Slf4j
final class JwtKeyMaterial {

    private static final int MIN_RSA_BITS = 2048;

    private final RSAKey signingKey;
    private final JWKSet publicJwkSet;

    private JwtKeyMaterial(RSAKey signingKey, JWKSet publicJwkSet) {
        this.signingKey = signingKey;
        this.publicJwkSet = publicJwkSet;
    }

    static JwtKeyMaterial load(JwtProperties properties, ResourceLoader resourceLoader) {
        RSAKey activeSigningKey = loadActiveSigningKey(properties, resourceLoader);

        List<JWK> publicJwks = new ArrayList<>();
        Set<String> seenKids = new HashSet<>();

        RSAKey activePublicJwk = activeSigningKey.toPublicJWK();
        publicJwks.add(activePublicJwk);
        seenKids.add(activePublicJwk.getKeyID());

        for (JwtProperties.PreviousPublicKey prev : properties.previousPublicKeys()) {
            if (prev.publicKey() == null || prev.publicKey().isBlank()) {
                throw new IllegalArgumentException("sawt.jwt.previous-public-keys entries must provide publicKey");
            }
            RSAPublicKey prevPublicKey = parseRsaPublicKey(resolveContent(prev.publicKey(), resourceLoader));
            RSAKey prevJwk = buildPublicJwk(prevPublicKey, normalizeBlank(prev.keyId()));
            if (!seenKids.add(prevJwk.getKeyID())) {
                throw new IllegalArgumentException("Duplicate JWT key ID detected: " + prevJwk.getKeyID());
            }
            publicJwks.add(prevJwk);
        }

        return new JwtKeyMaterial(activeSigningKey, new JWKSet(publicJwks));
    }

    RSAKey signingKey() {
        return signingKey;
    }

    String activeKeyId() {
        return signingKey.getKeyID();
    }

    JWKSet publicJwkSet() {
        return publicJwkSet;
    }

    private static RSAKey loadActiveSigningKey(JwtProperties properties, ResourceLoader resourceLoader) {
        if (properties.privateKey() == null) {
            // Only reachable when allowEphemeralKey == true (enforced by JwtProperties)
            log.warn("Generated ephemeral RSA-2048 JWT signing key (dev/test only). Configure JWT_PRIVATE_KEY in production.");
            KeyPair pair = generateRsa2048KeyPair();
            return buildSigningJwk((RSAPublicKey) pair.getPublic(), pair.getPrivate(), properties.keyId());
        }

        String resolved = resolveContent(properties.privateKey(), resourceLoader);
        RSAPrivateCrtKey privateKey = parseRsaPrivateCrtKey(resolved);
        RSAPublicKey publicKey = derivePublicKey(privateKey);
        return buildSigningJwk(publicKey, privateKey, properties.keyId());
    }

    private static RSAKey buildSigningJwk(RSAPublicKey publicKey, PrivateKey privateKey, String configuredKid) {
        RSAKey publicJwk = buildPublicJwk(publicKey, configuredKid);
        return new RSAKey.Builder(publicJwk)
                .privateKey(privateKey)
                .build();
    }

    private static RSAKey buildPublicJwk(RSAPublicKey publicKey, String configuredKid) {
        validateKeyStrength(publicKey);
        RSAKey.Builder builder = new RSAKey.Builder(publicKey)
                .keyUse(KeyUse.SIGNATURE)
                .algorithm(JWSAlgorithm.RS256);

        if (configuredKid != null) {
            return builder.keyID(configuredKid).build();
        }

        try {
            String thumbprint = builder.build().computeThumbprint().toString();
            return builder.keyID(thumbprint).build();
        } catch (JOSEException ex) {
            throw new IllegalStateException("Failed to compute RFC 7638 JWK thumbprint", ex);
        }
    }

    private static KeyPair generateRsa2048KeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(MIN_RSA_BITS);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to generate ephemeral RSA-2048 keypair", ex);
        }
    }

    private static RSAPublicKey derivePublicKey(RSAPrivateCrtKey privateKey) {
        try {
            KeyFactory keyFactory = KeyFactory.getInstance("RSA");
            RSAPublicKeySpec spec = new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent());
            PublicKey derived = keyFactory.generatePublic(spec);
            return (RSAPublicKey) derived;
        } catch (GeneralSecurityException ex) {
            throw new IllegalArgumentException("Failed to derive RSA public key from PKCS#8 private key", ex);
        }
    }

    private static RSAPrivateCrtKey parseRsaPrivateCrtKey(String raw) {
        byte[] der = decodePemOrDer(raw, "PRIVATE KEY");
        try {
            PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
            if (!(key instanceof RSAPrivateCrtKey crtKey)) {
                throw new IllegalArgumentException("RSA private key must include CRT parameters (PKCS#8)");
            }
            return crtKey;
        } catch (GeneralSecurityException ex) {
            throw new IllegalArgumentException("Invalid PKCS#8 RSA private key", ex);
        }
    }

    private static RSAPublicKey parseRsaPublicKey(String raw) {
        byte[] der = decodePemOrDer(raw, "PUBLIC KEY");
        try {
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
            if (!(key instanceof RSAPublicKey rsaPublicKey)) {
                throw new IllegalArgumentException("Expected an RSA public key");
            }
            return rsaPublicKey;
        } catch (GeneralSecurityException ex) {
            throw new IllegalArgumentException("Invalid X.509 SPKI RSA public key", ex);
        }
    }

    private static void validateKeyStrength(RSAPublicKey publicKey) {
        int bitLength = publicKey.getModulus().bitLength();
        if (bitLength < MIN_RSA_BITS) {
            throw new IllegalArgumentException(
                    "RSA key size must be at least " + MIN_RSA_BITS + " bits (got " + bitLength + ")"
            );
        }
    }

    private static String resolveContent(String value, ResourceLoader resourceLoader) {
        String trimmed = value.trim();
        if (trimmed.startsWith("file:") || trimmed.startsWith("classpath:")) {
            Resource resource = resourceLoader.getResource(trimmed);
            try (var in = resource.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new IllegalArgumentException("Failed to read JWT key resource: " + trimmed, ex);
            }
        }
        return trimmed;
    }

    private static byte[] decodePemOrDer(String raw, String pemLabel) {
        String normalized = raw.replace("\\n", "\n").trim();
        if (!normalized.contains("-----BEGIN")) {
            byte[] decoded = Base64.getMimeDecoder().decode(normalized);
            String asText = new String(decoded, StandardCharsets.UTF_8).trim();
            if (!asText.contains("-----BEGIN")) {
                return decoded;
            }
            normalized = asText;
        }

        String beginMarker = "-----BEGIN " + pemLabel + "-----";
        String endMarker = "-----END " + pemLabel + "-----";
        if (!normalized.contains(beginMarker) || !normalized.contains(endMarker)) {
            throw new IllegalArgumentException("Expected PEM block with " + beginMarker);
        }

        String base64Body = normalized
                .replace(beginMarker, "")
                .replace(endMarker, "")
                .replaceAll("\\s+", "");
        return Base64.getDecoder().decode(base64Body);
    }

    private static String normalizeBlank(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }
}
