package com.sawt.common.notification;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class OutboxEventListenerTest {

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private OutboxRepository outboxRepository;

    @BeforeEach
    void setUp() {
        outboxRepository.deleteAll();
    }

    @Test
    void persistsOutboxRowWhenTransactionCommits() {
        NotificationRequested event = NotificationRequested.of(
                NotificationType.EMAIL_VERIFICATION,
                "user@example.com",
                "ar",
                Map.of("token", "tok-123")
        );

        transactionTemplate.executeWithoutResult(status -> eventPublisher.publishEvent(event));

        List<OutboxEntry> entries = outboxRepository.findAll();
        assertThat(entries).hasSize(1);
        OutboxEntry saved = entries.getFirst();
        assertThat(saved.getId()).isEqualTo(event.eventId());
        assertThat(saved.getStatus()).isEqualTo(OutboxEntry.STATUS_PENDING);
        assertThat(saved.getRoutingKey()).isEqualTo("email.email_verification");
        assertThat(saved.getPayload())
                .containsEntry("eventId", event.eventId().toString())
                .containsKey("params");
        assertThat(saved.getPayload().get("params").toString()).contains("tok-123");
    }

    @Test
    void doesNotPersistOutboxRowWhenTransactionRollsBack() {
        NotificationRequested event = NotificationRequested.of(
                NotificationType.PASSWORD_RESET,
                "user@example.com",
                "en",
                Map.of("token", "tok-rollback")
        );

        transactionTemplate.executeWithoutResult(status -> {
            eventPublisher.publishEvent(event);
            status.setRollbackOnly();
        });

        assertThat(outboxRepository.findAll()).isEmpty();
    }

    @Test
    void doesNotPersistOutboxRowOutsideTransaction() {
        NotificationRequested event = NotificationRequested.of(
                NotificationType.EMAIL_VERIFICATION,
                "user@example.com",
                "en",
                Map.of("token", "tok-notx")
        );

        eventPublisher.publishEvent(event);

        assertThat(outboxRepository.findAll()).isEmpty();
    }
}
