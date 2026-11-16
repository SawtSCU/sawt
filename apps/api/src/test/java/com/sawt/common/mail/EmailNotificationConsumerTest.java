package com.sawt.common.mail;

import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.NotificationType;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class EmailNotificationConsumerTest {

    @Test
    void rendersAndSendsOnceAndSkipsDuplicateEventId() {
        MailTemplateRenderer renderer = new MailTemplateRenderer();
        MailSender sender = mock(MailSender.class);
        EmailNotificationConsumer consumer = new EmailNotificationConsumer(renderer, sender);

        NotificationRequested event = NotificationRequested.of(
                NotificationType.EMAIL_VERIFICATION, "user@example.com", "en", Map.of("token", "tok-1"));

        consumer.handle(event);
        consumer.handle(event);

        verify(sender, times(1)).send(any(MailMessage.class));
    }

    @Test
    void rejectsWithoutRequeueOnPermanentFailure() {
        MailTemplateRenderer renderer = new MailTemplateRenderer();
        MailSender sender = mock(MailSender.class);
        doThrow(new MailDeliveryException("bad auth", null, false)).when(sender).send(any());
        EmailNotificationConsumer consumer = new EmailNotificationConsumer(renderer, sender);

        NotificationRequested event = NotificationRequested.of(
                NotificationType.EMAIL_VERIFICATION, "user@example.com", "en", Map.of("token", "tok-1"));

        assertThatThrownBy(() -> consumer.handle(event))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }

    @Test
    void rethrowsRetryableFailureAndForgetsEventIdForRedelivery() {
        MailTemplateRenderer renderer = new MailTemplateRenderer();
        MailSender sender = mock(MailSender.class);
        doThrow(new MailDeliveryException("timeout", null, true))
                .doNothing()
                .when(sender).send(any());
        EmailNotificationConsumer consumer = new EmailNotificationConsumer(renderer, sender);

        NotificationRequested event = NotificationRequested.of(
                NotificationType.PASSWORD_RESET, "user@example.com", "en", Map.of("token", "tok-2"));

        assertThatThrownBy(() -> consumer.handle(event))
                .isInstanceOf(MailDeliveryException.class);

        consumer.handle(event);
        verify(sender, times(2)).send(any(MailMessage.class));
    }
}
