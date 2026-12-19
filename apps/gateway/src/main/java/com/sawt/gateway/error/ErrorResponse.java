package com.sawt.gateway.error;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Standardized JSON error envelope matching {@code apps/api}'s {@code ErrorResponse} contract.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorResponse(
        String code,
        String message,
        String requestId
) {
}
