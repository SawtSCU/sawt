package com.sawt.common.mail;

import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.NotificationType;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MailTemplateRendererTest {

    private final MailTemplateRenderer renderer = new MailTemplateRenderer();

    @Test
    void rendersArabicRtlVerificationEmailAndEscapesHtml() {
        NotificationRequested event = NotificationRequested.of(
                NotificationType.EMAIL_VERIFICATION,
                "user@example.com",
                "ar",
                Map.of(
                        "token", "raw-secret-token",
                        "actionUrl", "https://sawt.app/auth/verify-email?token=<script>alert(1)</script>"
                )
        );

        MailMessage message = renderer.render(event);

        assertThat(message.to()).isEqualTo("user@example.com");
        assertThat(message.subject()).isEqualTo("تأكيد حسابك في صوت");
        assertThat(message.htmlBody()).contains("dir=\"rtl\"");
        assertThat(message.htmlBody()).contains("href=\"https://sawt.app/auth/verify-email?token=&lt;script&gt;alert(1)&lt;/script&gt;\"");
        assertThat(message.htmlBody()).contains("&lt;script&gt;alert(1)&lt;/script&gt;");
        assertThat(message.htmlBody()).doesNotContain("<script>");
        assertThat(message.htmlBody()).doesNotContain("raw-secret-token");
        assertThat(message.textBody()).contains("https://sawt.app/auth/verify-email?token=<script>alert(1)</script>");
        assertThat(message.textBody()).doesNotContain("raw-secret-token");
    }

    @Test
    void fallsBackToEnglishWhenLocaleTemplatesAreMissing() {
        String actionUrl = "https://sawt.app/auth/reset-password?token=reset-999";
        NotificationRequested event = NotificationRequested.of(
                NotificationType.PASSWORD_RESET,
                "user@example.com",
                "fr",
                Map.of(
                        "token", "reset-999",
                        "actionUrl", actionUrl
                )
        );

        MailMessage message = renderer.render(event);

        assertThat(message.subject()).isEqualTo("Reset your Sawt password");
        assertThat(message.htmlBody()).contains("lang=\"en\"");
        assertThat(message.htmlBody()).contains("href=\"" + actionUrl + "\"");
        assertThat(message.htmlBody()).contains(actionUrl);
        assertThat(message.textBody()).contains(actionUrl);
    }
}
