package com.sawt.user.dto;

import java.util.UUID;

/**
 * Result of resolving or provisioning a Google-authenticated user in {@code com.sawt.user}.
 *
 * @param userId internal user UUID
 * @param newlyCreated {@code true} if a brand-new user account was created
 * @param linkedExisting {@code true} if an existing email account was linked to this Google {@code sub}
 * @param clearedUnverifiedPassword {@code true} if an unverified password hash was cleared during linking
 */
public record GoogleUserProvisionResult(
        UUID userId,
        boolean newlyCreated,
        boolean linkedExisting,
        boolean clearedUnverifiedPassword
) {}
