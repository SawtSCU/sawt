package com.sawt.user.dto;

import java.util.UUID;

/**
 * Read-only credentials projection shared with the {@code com.sawt.auth} slice for identity verification.
 *
 * @param userId unique identifier of the user
 * @param email normalized email address
 * @param passwordHash Argon2id password hash (may be null for OAuth-only users)
 * @param emailVerified whether the email has been confirmed
 */
public record UserCredentialsView(
        UUID userId,
        String email,
        String passwordHash,
        boolean emailVerified
) {}
