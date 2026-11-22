package com.sawt.common.mail;

import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.RabbitTopologyConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/**
 * RabbitMQ consumer for email notification events dispatched to {@code notifications.email}.
 * <p>
 * Uses PostgreSQL-backed atomic deduplication ({@code processed_email_events}) so duplicate broker
 * redeliveries are safely ignored across multiple application instances and restarts. Distinguishes
 * between retryable mail errors (re-thrown for broker-level retry) and non-retryable fatal errors
 * (rejected without requeueing to avoid queue poisoning).
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "sawt.notification.consumer-enabled", havingValue = "true", matchIfMissing = true)
class EmailNotificationConsumer {

    private final MailTemplateRenderer templateRenderer;
    private final MailSender mailSender;
    private final ProcessedEmailEventRepository processedEvents;

    EmailNotificationConsumer(
            MailTemplateRenderer templateRenderer,
            MailSender mailSender,
            ProcessedEmailEventRepository processedEvents) {
        this.templateRenderer = templateRenderer;
        this.mailSender = mailSender;
        this.processedEvents = processedEvents;
    }

    /**
     * Consumes a {@link NotificationRequested} event, renders its template, and dispatches the email.
     *
     * @param event integration event describing the requested email notification
     * @throws AmqpRejectAndDontRequeueException if delivery suffers a permanent fatal failure
     * @throws MailDeliveryException if delivery suffers a transient failure and should be retried
     */
    @RabbitListener(queues = RabbitTopologyConfig.EMAIL_QUEUE)
    void handle(NotificationRequested event) {
        // Atomically claim the event in PostgreSQL across all instances before doing external SMTP I/O
        if (processedEvents.claim(event.eventId(), Instant.now()) == 0) {
            log.info("Skipping duplicate notification event {}", event.eventId());
            return;
        }

        try {
            MailMessage message = templateRenderer.render(event);
            mailSender.send(message);
            log.info("Delivered {} email to {} (event {})",
                    event.type(), MaskUtil.email(event.to()), event.eventId());
        } catch (MailDeliveryException ex) {
            // Release claim on failure so broker retries or manual DLQ replays are not skipped as duplicates
            releaseSafely(event.eventId());

            if (!ex.isRetryable()) {
                // Permanent failures (bad recipient address, authentication failure) must not be requeued
                log.error("Permanent failure sending {} email to {} (event {}): {}",
                        event.type(), MaskUtil.email(event.to()), event.eventId(), ex.getMessage());
                throw new AmqpRejectAndDontRequeueException(ex);
            }

            // Transient failures (e.g. SMTP connection timeout) are re-thrown for RabbitMQ backoff / DLQ routing
            log.warn("Transient failure sending {} email to {} (event {}): {}",
                    event.type(), MaskUtil.email(event.to()), event.eventId(), ex.getMessage());
            throw ex;
        } catch (RuntimeException ex) {
            releaseSafely(event.eventId());
            throw ex;
        }
    }

    private void releaseSafely(UUID eventId) {
        try {
            processedEvents.release(eventId);
        } catch (RuntimeException releaseEx) {
            log.error("Failed to release deduplication claim for notification event {}", eventId, releaseEx);
        }
    }
}
