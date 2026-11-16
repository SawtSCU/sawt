package com.sawt.common.exception;

import com.sawt.common.security.RequestIdFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.ArrayList;
import java.util.List;

/**
 * Centralized {@link RestControllerAdvice} translating domain, validation, JSON parsing,
 * security, and unexpected exceptions into standardized {@link ErrorResponse} payloads
 * correlated with {@code X-Request-Id}.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** Handles explicit business/domain errors thrown via {@link ApiException}. */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorResponse> handleApiException(ApiException ex) {
        String requestId = RequestIdFilter.getCurrentRequestId();
        log.warn("API Exception [{}]: {} (requestId={})", ex.getCode(), ex.getMessage(), requestId);

        ErrorResponse response = new ErrorResponse(ex.getCode(), ex.getMessage(), ex.getDetails(), requestId);
        return ResponseEntity.status(ex.getStatus()).body(response);
    }

    /** Maps Bean Validation ({@code @Valid}) failures to {@code 400 VALIDATION_FAILED} with field details. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidationException(MethodArgumentNotValidException ex) {
        String requestId = RequestIdFilter.getCurrentRequestId();
        List<ValidationErrorDetail> details = new ArrayList<>();

        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            String code = fieldError.getCode() != null ? fieldError.getCode().toUpperCase() : "INVALID";
            details.add(new ValidationErrorDetail(fieldError.getField(), code, fieldError.getDefaultMessage()));
        }

        ErrorResponse response = new ErrorResponse(
                "VALIDATION_FAILED",
                "One or more fields are invalid.",
                details,
                requestId
        );
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    /** Maps unreadable or invalid JSON request bodies to {@code 400 MALFORMED_JSON}. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleNotReadable(HttpMessageNotReadableException ex) {
        String requestId = RequestIdFilter.getCurrentRequestId();
        ErrorResponse response = new ErrorResponse("MALFORMED_JSON", "Malformed JSON request body.", requestId);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ErrorResponse> handleAccessDenied(AccessDeniedException ex) {
        String requestId = RequestIdFilter.getCurrentRequestId();
        ErrorResponse response = new ErrorResponse("FORBIDDEN", "Access denied.", requestId);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(response);
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ErrorResponse> handleAuthException(AuthenticationException ex) {
        String requestId = RequestIdFilter.getCurrentRequestId();
        ErrorResponse response = new ErrorResponse("UNAUTHORIZED", "Full authentication is required to access this resource.", requestId);
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(response);
    }

    /** Catch-all fallback that hides internal stack traces behind a generic {@code 500} response. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGenericException(Exception ex) {
        String requestId = RequestIdFilter.getCurrentRequestId();
        log.error("Unhandled server error (requestId={})", requestId, ex);

        ErrorResponse response = new ErrorResponse("INTERNAL_SERVER_ERROR", "An unexpected error occurred.", requestId);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
    }
}
