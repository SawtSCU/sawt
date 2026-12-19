package com.sawt.user.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * Read-only account snapshot shared with {@code com.sawt.auth} and {@code com.sawt.account}
 * for credential verification, grace-period lockout checks, and pre-erasure email snapshots.
 */
public record UserAccountSnapshot(
        UUID userId,
        String email,
        String passwordHash,
        String googleSub,
        boolean emailVerified,
        UserStatus status,
        Instant deleteAfter,
        String interfaceLanguage
) {
    public boolean isPendingDeletion() {
        return status == UserStatus.PENDING_DELETION;
    }
}
