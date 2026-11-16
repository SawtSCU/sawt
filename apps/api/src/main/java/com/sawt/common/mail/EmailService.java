package com.sawt.common.mail;

/**
 * Abstraction for transactional authentication emails (verification and password reset).
 * Allows swapping the local Mailpit adapter with a production SMTP/API provider without
 * modifying the {@code com.sawt.auth} slice.
 */
public interface EmailService {

    /**
     * Dispatches an account email-verification message containing the raw one-time token.
     */
    void sendVerificationEmail(String toEmail, String rawToken);

    /**
     * Dispatches a password-reset message containing the raw one-time token.
     */
    void sendPasswordResetEmail(String toEmail, String rawToken);
}
