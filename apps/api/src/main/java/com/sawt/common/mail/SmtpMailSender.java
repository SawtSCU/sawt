package com.sawt.common.mail;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * SMTP implementation of {@link MailSender} delegating to Spring's {@link JavaMailSender}.
 * <p>
 * Constructs multipart MIME messages using UTF-8 encoding and translates low-level mail
 * exceptions into domain {@link MailDeliveryException} instances with explicit retry semantics.
 */
@Component
@EnableConfigurationProperties(MailProperties.class)
class SmtpMailSender implements MailSender {

    private final JavaMailSender javaMailSender;
    private final MailProperties mailProperties;

    SmtpMailSender(JavaMailSender javaMailSender, MailProperties mailProperties) {
        this.javaMailSender = javaMailSender;
        this.mailProperties = mailProperties;
    }

    /**
     * Constructs and transmits a multipart MIME email over SMTP.
     *
     * @param message rendered email payload
     * @throws MailDeliveryException if transmission fails; retryable flag is determined by exception type
     */
    @Override
    public void send(MailMessage message) {
        try {
            MimeMessage mimeMessage = javaMailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, true, StandardCharsets.UTF_8.name());
            helper.setFrom(mailProperties.from());
            helper.setTo(message.to());
            helper.setSubject(message.subject());

            // Provide both plain text and HTML alternatives when available for optimal mail client compatibility
            if (message.textBody() != null && !message.textBody().isBlank()) {
                helper.setText(message.textBody(), message.htmlBody());
            } else {
                helper.setText(message.htmlBody(), true);
            }
            javaMailSender.send(mimeMessage);
        } catch (MailAuthenticationException | MailParseException | MessagingException ex) {
            // Authentication, parse errors, and bad MIME structure will never succeed on retry
            throw new MailDeliveryException("Permanent mail failure: " + ex.getMessage(), ex, false);
        } catch (MailException ex) {
            // Transient connection drops, socket timeouts, or rate limits are safe to retry
            throw new MailDeliveryException("Transient mail failure: " + ex.getMessage(), ex, true);
        }
    }
}
