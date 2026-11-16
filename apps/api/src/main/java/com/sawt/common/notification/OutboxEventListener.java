package com.sawt.common.notification;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.ObjectMapper;

/**
 * Transactional event listener that bridges in-process domain events to the outbox table.
 * <p>
 * Listens for {@link NotificationRequested} Spring application events and writes corresponding
 * pending records into {@code event_outbox} during the {@link TransactionPhase#BEFORE_COMMIT} phase,
 * guaranteeing atomicity between domain state mutations and outbound notification scheduling.
 */
@Component
@EnableConfigurationProperties(NotificationProperties.class)
class OutboxEventListener {

    private final OutboxRepository outboxRepository;
    private final ObjectMapper objectMapper;

    OutboxEventListener(OutboxRepository outboxRepository, ObjectMapper objectMapper) {
        this.outboxRepository = outboxRepository;
        this.objectMapper = objectMapper;
    }

    /**
     * Intercepts notification events and records them in the outbox table within the caller's transaction.
     * <p>
     * Using {@link TransactionPhase#BEFORE_COMMIT} ensures that the outbox record is persisted in the exact
     * same database commit as the business mutation (e.g. user creation or password reset). If the caller's
     * transaction rolls back, no notification will be enqueued, preventing phantom messages.
     *
     * @param event the requested notification domain event
     */
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    void onNotificationRequested(NotificationRequested event) {
        String payload = objectMapper.writeValueAsString(event);
        String routingKey = "email." + event.type().name().toLowerCase();
        outboxRepository.save(OutboxEntry.pending(
                event.eventId(),
                "NotificationRequested",
                routingKey,
                payload
        ));
    }
}
