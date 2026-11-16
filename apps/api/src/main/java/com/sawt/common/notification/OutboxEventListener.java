package com.sawt.common.notification;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.ObjectMapper;

@Component
@EnableConfigurationProperties(NotificationProperties.class)
class OutboxEventListener {

    private final OutboxRepository outboxRepository;
    private final ObjectMapper objectMapper;

    OutboxEventListener(OutboxRepository outboxRepository, ObjectMapper objectMapper) {
        this.outboxRepository = outboxRepository;
        this.objectMapper = objectMapper;
    }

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
