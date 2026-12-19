package com.sawt.user.dto;

/**
 * Account lifecycle state mirrored in {@code users.status} (enforced by {@code ck_users_status}).
 */
public enum UserStatus {
    ACTIVE,
    PENDING_DELETION
}
