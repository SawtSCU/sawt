package com.sawt.common.exception;

import org.springframework.http.HttpStatus;

import java.io.Serial;
import java.util.List;
import java.util.Map;

/**
 * Domain/application exception carrying an HTTP status, machine-readable error {@code code},
 * human-readable message, optional field-level validation details, and optional contextual metadata.
 * Caught by {@link GlobalExceptionHandler} and serialized into {@link ErrorResponse}.
 */
public class ApiException extends RuntimeException {
    @Serial
    private static final long serialVersionUID = 1L;

    private final HttpStatus status;
    private final String code;
    private final transient List<ValidationErrorDetail> details;
    private final transient Map<String, Object> metadata;

    public ApiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = null;
        this.metadata = null;
    }

    public ApiException(HttpStatus status, String code, String message, List<ValidationErrorDetail> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
        this.metadata = null;
    }

    public ApiException(HttpStatus status, String code, String message, Map<String, Object> metadata) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = null;
        this.metadata = metadata;
    }

    public HttpStatus getStatus() { return status; }
    public String getCode() { return code; }
    public List<ValidationErrorDetail> getDetails() { return details; }
    public Map<String, Object> getMetadata() { return metadata; }
}
