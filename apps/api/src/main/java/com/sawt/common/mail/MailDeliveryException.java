package com.sawt.common.mail;

/**
 * Thrown when outbound email delivery fails, carrying a flag indicating whether the failure
 * is transient and safe to retry or permanent and destined for rejection/dead-lettering.
 */
public class MailDeliveryException extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private final boolean retryable;

    /**
     * Constructs a mail delivery exception with failure classification.
     *
     * @param message failure detail message
     * @param cause underlying cause (e.g. SMTP or parser exception)
     * @param retryable {@code true} if a subsequent delivery attempt might succeed (e.g. connection timeout);
     *                  {@code false} if failure is fatal (e.g. invalid credentials or malformed address)
     */
    public MailDeliveryException(String message, Throwable cause, boolean retryable) {
        super(message, cause);
        this.retryable = retryable;
    }

    /**
     * Indicates whether the delivery operation can be retried.
     *
     * @return {@code true} if retryable, {@code false} otherwise
     */
    public boolean isRetryable() {
        return retryable;
    }
}
