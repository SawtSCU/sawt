package com.sawt.common.mail;

public interface EmailService {
    void sendVerificationEmail(String toEmail, String rawToken);
    void sendPasswordResetEmail(String toEmail, String rawToken);
}
