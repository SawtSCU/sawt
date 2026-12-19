package com.sawt.account.dto;

import java.time.Instant;

/**
 * Response body returned by {@code DELETE /api/v1/users/me} with HTTP {@code 202 Accepted}.
 */
public record DeleteAccountResponse(
        String status,
        Instant deleteAfter
) {}
