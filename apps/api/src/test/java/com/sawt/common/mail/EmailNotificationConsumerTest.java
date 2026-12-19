package com.sawt.common.mail;

import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.NotificationType;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmailNotificationConsumerTest {

    @Test
    void rendersAndSendsOnceAndSkipsDuplicateEventId() {
        MailTemplateRenderer renderer = new MailTemplateRenderer();
        MailSender sender = mock(MailSender.class);
        ProcessedEmailEventRepository repository = mock(ProcessedEmailEventRepository.class);
        when(repository.claim(any(UUID.class), any(Instant.class))).thenReturn(1, 0);
        EmailNotificationConsumer consumer = new EmailNotificationConsumer(renderer, sender, repository);

        NotificationRequested event = NotificationRequested.of(
                NotificationType.EMAIL_VERIFICATION, "user@example.com", "en",
                Map.of("token", "tok-1", "actionUrl", "https://sawt.app/auth/verify-email?token=tok-1"));

        consumer.handle(event);
        consumer.handle(event);

        verify(sender, times(1)).send(any(MailMessage.class));
        verify(repository, never()).release(any());
    }

    @Test
    void rejectsWithoutRequeueAndReleasesClaimOnPermanentFailure() {
        MailTemplateRenderer renderer = new MailTemplateRenderer();
        MailSender sender = mock(MailSender.class);
        ProcessedEmailEventRepository repository = mock(ProcessedEmailEventRepository.class);
        when(repository.claim(any(UUID.class), any(Instant.class))).thenReturn(1);
        doThrow(new MailDeliveryException("bad auth", null, false)).when(sender).send(any());
        EmailNotificationConsumer consumer = new EmailNotificationConsumer(renderer, sender, repository);

        NotificationRequested event = NotificationRequested.of(
                NotificationType.EMAIL_VERIFICATION, "user@example.com", "en",
                Map.of("token", "tok-1", "actionUrl", "https://sawt.app/auth/verify-email?token=tok-1"));

        assertThatThrownBy(() -> consumer.handle(event))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
        verify(repository).release(eq(event.eventId()));
    }

    @Test
    void rethrowsRetryableFailureAndReleasesClaimForRedelivery() {
        MailTemplateRenderer renderer = new MailTemplateRenderer();
        MailSender sender = mock(MailSender.class);
        ProcessedEmailEventRepository repository = mock(ProcessedEmailEventRepository.class);
        when(repository.claim(any(UUID.class), any(Instant.class))).thenReturn(1, 1);
        doThrow(new MailDeliveryException("timeout", null, true))
                .doNothing()
                .when(sender).send(any());
        EmailNotificationConsumer consumer = new EmailNotificationConsumer(renderer, sender, repository);

        NotificationRequested event = NotificationRequested.of(
                NotificationType.PASSWORD_RESET, "user@example.com", "en",
                Map.of("token", "tok-2", "actionUrl", "https://sawt.app/auth/reset-password?token=tok-2"));

        assertThatThrownBy(() -> consumer.handle(event))
                .isInstanceOf(MailDeliveryException.class);
        verify(repository).release(eq(event.eventId()));

        consumer.handle(event);
        verify(sender, times(2)).send(any(MailMessage.class));
    }

    @Test
    void releasesClaimWhenTemplateRenderingThrowsUnexpectedException() {
        MailTemplateRenderer renderer = mock(MailTemplateRenderer.class);
        MailSender sender = mock(MailSender.class);
        ProcessedEmailEventRepository repository = mock(ProcessedEmailEventRepository.class);
        when(repository.claim(any(UUID.class), any(Instant.class))).thenReturn(1);
        when(renderer.render(any())).thenThrow(new IllegalStateException("template error"));
        EmailNotificationConsumer consumer = new EmailNotificationConsumer(renderer, sender, repository);

        NotificationRequested event = NotificationRequested.of(
                NotificationType.EMAIL_VERIFICATION, "user@example.com", "en",
                Map.of("token", "tok-3", "actionUrl", "https://sawt.app/auth/verify-email?token=tok-3"));

        assertThatThrownBy(() -> consumer.handle(event))
                .isInstanceOf(IllegalStateException.class);
        verify(repository).release(eq(event.eventId()));
        verify(sender, never()).send(any());
    }
}
