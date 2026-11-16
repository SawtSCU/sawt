package com.sawt.common.mail;

/**
 * Exception thrown when email delivery fails, indicating whether a retry may succeed.
 */
public class MailDeliveryException extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private final boolean retryable;

    public MailDeliveryException(String message, Throwable cause, boolean retryable) {
        super(message, cause);
        this.retryable = retryable;
    }

    public boolean isRetryable() {
        return retryable;
    }
}
