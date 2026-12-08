package com.sawt.auth;

/**
 * Verified identity claims extracted from a Google OIDC ID token.
 */
public record GoogleUserClaims(
        String sub,
        String email,
        boolean emailVerified,
        String givenName,
        String familyName,
        String fullName,
        String pictureUrl
) {}
