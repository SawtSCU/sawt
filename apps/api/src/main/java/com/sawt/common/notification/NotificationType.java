package com.sawt.common.notification;

import java.util.Locale;

/**
 * Supported notification types and email templates routed through the outbox and messaging pipeline.
 * <p>
 * Each type maps directly to an AMQP routing key (e.g. {@code email.email_verification})
 * and template file prefixes under {@code templates/mail/}.
 */
public enum NotificationType {

    /** Email verification message carrying OTP code or activation link for newly registered accounts. */
    EMAIL_VERIFICATION,

    /** Password reset message carrying OTP code or reset link for password recovery flows. */
    PASSWORD_RESET,

    /** Notice confirming that an account has been scheduled for deletion after the grace period. */
    ACCOUNT_DELETION_SCHEDULED,

    /** Final confirmation sent after permanent account erasure has completed. */
    ACCOUNT_DELETION_COMPLETED;

    public String routingKey() {
        return "email." + name().toLowerCase(Locale.ROOT);
    }
}
