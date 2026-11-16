package com.sawt.common.exception;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * Standardized JSON error envelope returned by all Sawt API error handlers.
 * Includes a machine-readable {@code code}, human-readable {@code message}, optional
 * {@code details} for field validation errors, and the {@code requestId} correlation token.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorResponse(
        String code,
        String message,
        List<ValidationErrorDetail> details,
        String requestId
) {
    public ErrorResponse(String code, String message, String requestId) {
        this(code, message, null, requestId);
    }
}
