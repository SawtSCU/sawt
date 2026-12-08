package com.sawt.common.security;

import org.springframework.security.oauth2.jwt.Jwt;

import java.util.UUID;

/**
 * Utility methods for extracting typed claims from verified Spring Security {@link Jwt} principals.
 */
public final class JwtUtils {

    private JwtUtils() {
    }

    public static UUID userId(Jwt jwt) {
        return UUID.fromString(jwt.getSubject());
    }
}
