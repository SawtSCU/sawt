package com.sawt.common.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/**
 * Development {@link EmailService} implementation that sends HTML emails over SMTP
 * to a local Mailpit instance (default {@code localhost:1025}) for inspection in Mailpit's Web UI.
 */
@Service
public class MailpitEmailService implements EmailService {

    private static final Logger log = LoggerFactory.getLogger(MailpitEmailService.class);

    private final JavaMailSender mailSender;

    public MailpitEmailService(JavaMailSender mailSender) {
        this.mailSender = mailSender;
    }

    @Override
    @Async
    public void sendVerificationEmail(String toEmail, String rawToken) {
        sendHtml(toEmail, "Verify your Sawt account", "<p>Your verification token: <b>" + rawToken + "</b></p>");
    }

    @Override
    @Async
    public void sendPasswordResetEmail(String toEmail, String rawToken) {
        sendHtml(toEmail, "Reset your Sawt password", "<p>Your password reset token: <b>" + rawToken + "</b></p>");
    }

    private void sendHtml(String to, String subject, String body) {
        try {
            mailSender.send(mimeMessage -> {
                MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, "UTF-8");
                helper.setFrom("noreply@sawt.app");
                helper.setTo(to);
                helper.setSubject(subject);
                helper.setText(body, true);
            });
        } catch (MailException ex) {
            // Log instead of failing the HTTP request so local development remains usable if Mailpit is stopped
            log.warn("Failed to send email to {} via Mailpit (is Mailpit running on port 1025?): {}", to, ex.getMessage());
        }
    }
}
