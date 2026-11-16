package com.sawt.common.exception;

import org.springframework.http.HttpStatus;

import java.io.Serial;
import java.util.List;

/**
 * Domain/application exception carrying an HTTP status, machine-readable error {@code code},
 * human-readable message, and optional field-level validation details.
 * Caught by {@link GlobalExceptionHandler} and serialized into {@link ErrorResponse}.
 */
public class ApiException extends RuntimeException {
    @Serial
    private static final long serialVersionUID = 1L;

    private final HttpStatus status;
    private final String code;
    private final transient List<ValidationErrorDetail> details;

    public ApiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = null;
    }

    public ApiException(HttpStatus status, String code, String message, List<ValidationErrorDetail> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }

    public HttpStatus getStatus() { return status; }
    public String getCode() { return code; }
    public List<ValidationErrorDetail> getDetails() { return details; }
}
