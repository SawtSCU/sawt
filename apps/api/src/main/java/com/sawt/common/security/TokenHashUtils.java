package com.sawt.common.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Cryptographic utility providing secure random token generation and deterministic SHA-256 hashing.
 * <p>
 * Raw opaque tokens (such as refresh tokens and password reset tokens) are generated using
 * {@link SecureRandom} and must always be stored in the database only in their SHA-256 hashed form
 * to protect against credential exposure in the event of database compromise.
 */
public final class TokenHashUtils {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();

    private TokenHashUtils() {}

    /**
     * Generates a 256-bit (32-byte) cryptographically random URL-safe string (43 characters).
     *
     * @return opaque random token string safe for URL query parameters and JSON payloads
     */
    public static String generateOpaqueToken() {
        byte[] randomBytes = new byte[32];
        SECURE_RANDOM.nextBytes(randomBytes);
        return URL_ENCODER.encodeToString(randomBytes);
    }

    /**
     * Computes the lowercase 64-character hexadecimal SHA-256 digest of a raw token string.
     * <p>
     * Used to hash opaque tokens prior to database persistence and for constant-time lookup matching.
     *
     * @param rawToken raw unhashed token string
     * @return 64-character lowercase hex string
     */
    public static String sha256Hex(String rawToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm not available", ex);
        }
    }
}
