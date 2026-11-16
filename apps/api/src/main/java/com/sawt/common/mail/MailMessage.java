package com.sawt.common.mail;

/**
 * Provider-agnostic outbound email payload containing recipient, subject, and multipart content.
 *
 * @param to destination email address of the recipient
 * @param subject rendered email subject line
 * @param htmlBody rendered HTML body content
 * @param textBody rendered plain-text alternative body content (may be null or blank)
 */
public record MailMessage(
        String to,
        String subject,
        String htmlBody,
        String textBody
) {
}
