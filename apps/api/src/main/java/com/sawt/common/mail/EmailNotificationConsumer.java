package com.sawt.common.mail;

import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.RabbitTopologyConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
@ConditionalOnProperty(name = "sawt.notification.consumer-enabled", havingValue = "true", matchIfMissing = true)
class EmailNotificationConsumer {

    private static final Logger log = LoggerFactory.getLogger(EmailNotificationConsumer.class);
    private static final Duration DEDUPE_TTL = Duration.ofMinutes(10);
    private static final int MAX_CACHE_SIZE = 2048;

    private final MailTemplateRenderer templateRenderer;
    private final MailSender mailSender;
    private final Map<UUID, Instant> processedEvents = new ConcurrentHashMap<>();

    EmailNotificationConsumer(MailTemplateRenderer templateRenderer, MailSender mailSender) {
        this.templateRenderer = templateRenderer;
        this.mailSender = mailSender;
    }

    @RabbitListener(queues = RabbitTopologyConfig.EMAIL_QUEUE)
    void handle(NotificationRequested event) {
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
            processedEvents.remove(event.eventId());
            if (!ex.isRetryable()) {
                log.error("Permanent failure sending {} email to {} (event {}): {}",
                        event.type(), MaskUtil.email(event.to()), event.eventId(), ex.getMessage());
                throw new AmqpRejectAndDontRequeueException(ex);
            }
            log.warn("Transient failure sending {} email to {} (event {}): {}",
                    event.type(), MaskUtil.email(event.to()), event.eventId(), ex.getMessage());
            throw ex;
        }
    }

    private boolean markIfFirstTime(UUID eventId) {
        Instant now = Instant.now();
        if (processedEvents.size() > MAX_CACHE_SIZE) {
            processedEvents.entrySet().removeIf(e -> e.getValue().isBefore(now));
        }
        Instant expiresAt = now.plus(DEDUPE_TTL);
        Instant existing = processedEvents.putIfAbsent(eventId, expiresAt);
        if (existing == null) {
            return true;
        }
        if (existing.isBefore(now)) {
            processedEvents.replace(eventId, existing, expiresAt);
            return true;
        }
        return false;
    }
}
