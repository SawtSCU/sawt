package com.sawt.common.exception;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;

/**
 * Standardized JSON error envelope returned by all Sawt API error handlers.
 * Includes a machine-readable {@code code}, human-readable {@code message}, optional
 * {@code details} for field validation errors, optional {@code metadata} for structured
 * contextual data (e.g. {@code deleteAfter} on {@code ACCOUNT_PENDING_DELETION}),
 * and the {@code requestId} correlation token.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorResponse(
        String code,
        String message,
        List<ValidationErrorDetail> details,
        String requestId,
        Map<String, Object> metadata
) {
    public ErrorResponse(String code, String message, String requestId) {
        this(code, message, null, requestId, null);
    }

    public ErrorResponse(String code, String message, List<ValidationErrorDetail> details, String requestId) {
        this(code, message, details, requestId, null);
    }
}
