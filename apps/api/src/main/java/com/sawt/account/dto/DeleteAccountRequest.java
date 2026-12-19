package com.sawt.account.dto;

import jakarta.validation.constraints.Size;

/**
 * Request body for {@code DELETE /api/v1/users/me}.
 * Exactly one re-authentication factor must be provided: {@code password} (for password accounts)
 * or {@code googleIdToken} (for Google-authenticated accounts).
 */
public record DeleteAccountRequest(
        @Size(max = 256)
        String password,
        @Size(max = 4096)
        String googleIdToken
) {}
