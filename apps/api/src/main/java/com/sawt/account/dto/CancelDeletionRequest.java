package com.sawt.account.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Size;

/**
 * Request body for {@code POST /api/v1/auth/cancel-deletion}.
 * Accepts either {@code email} + {@code password} OR {@code googleIdToken}.
 */
public record CancelDeletionRequest(
        @Email
        @Size(max = 254)
        String email,
        @Size(max = 256)
        String password,
        @Size(max = 4096)
        String googleIdToken
) {}
