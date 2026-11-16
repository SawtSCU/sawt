package com.sawt.common.mail;

import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.RabbitTopologyConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * RabbitMQ consumer for email notification events dispatched to {@code notifications.email}.
 * <p>
 * Implements in-memory idempotent deduplication with sliding TTL expiration to guard against
 * duplicate broker redeliveries. Distinguishes between retryable mail errors (re-thrown for
 * broker-level retry) and non-retryable fatal errors (rejected without requeueing to avoid queue poisoning).
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "sawt.notification.consumer-enabled", havingValue = "true", matchIfMissing = true)
class EmailNotificationConsumer {

    /** Sliding window for deduplication cache entries. */
    private static final Duration DEDUPE_TTL = Duration.ofMinutes(10);

    /** Upper bound on in-memory deduplication cache size before trigger of expired entry eviction. */
    private static final int MAX_CACHE_SIZE = 2048;

    private final MailTemplateRenderer templateRenderer;
    private final MailSender mailSender;
    private final Map<UUID, Instant> processedEvents = new ConcurrentHashMap<>();

    EmailNotificationConsumer(MailTemplateRenderer templateRenderer, MailSender mailSender) {
        this.templateRenderer = templateRenderer;
        this.mailSender = mailSender;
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
        // Skip duplicate events already processed within the deduplication window
        if (!markIfFirstTime(event.eventId())) {
            log.info("Skipping duplicate notification event {}", event.eventId());
            return;
        }

        try {
            MailMessage message = templateRenderer.render(event);
            mailSender.send(message);
            log.info("Delivered {} email to {} (event {})",
                    event.type(), MaskUtil.email(event.to()), event.eventId());
        } catch (MailDeliveryException ex) {
            // Evict event from cache on failure so broker-retried attempts are not mistakenly treated as duplicates
            processedEvents.remove(event.eventId());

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
        }
    }

    /**
     * Atomically records the event ID in the deduplication cache if not already present or expired.
     *
     * @param eventId unique identifier of the notification event
     * @return {@code true} if this is the first time observing this event, {@code false} if duplicate
     */
    private boolean markIfFirstTime(UUID eventId) {
        Instant now = Instant.now();
        // Prevent unbounded memory growth by pruning expired entries when capacity threshold is exceeded
        if (processedEvents.size() > MAX_CACHE_SIZE) {
            processedEvents.entrySet().removeIf(e -> e.getValue().isBefore(now));
        }
        Instant expiresAt = now.plus(DEDUPE_TTL);
        Instant existing = processedEvents.putIfAbsent(eventId, expiresAt);
        if (existing == null) {
            return true;
        }
        // If entry has expired past TTL, allow reprocessing and refresh timestamp
        if (existing.isBefore(now)) {
            processedEvents.replace(eventId, existing, expiresAt);
            return true;
        }
        return false;
    }
}
