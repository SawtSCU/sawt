package com.sawt.common.mail;

/**
 * Provider-agnostic email payload.
 */
public record MailMessage(
        String to,
        String subject,
        String htmlBody,
        String textBody
) {
}
