package com.sawt.common.notification;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(OutboxRelayTest.StubPublisherConfig.class)
class OutboxRelayTest {

    @TestConfiguration
    static class StubPublisherConfig {
        @Bean
        StubNotificationPublisher stubNotificationPublisher() {
            return new StubNotificationPublisher();
        }
    }

    static class StubNotificationPublisher implements NotificationPublisher {
        final List<NotificationRequested> published = new CopyOnWriteArrayList<>();
        final AtomicBoolean shouldFail = new AtomicBoolean(false);

        @Override
        public void publish(NotificationRequested event) {
            if (shouldFail.get()) {
                throw new RuntimeException("Broker unavailable");
            }
            published.add(event);
        }

        void reset() {
            published.clear();
            shouldFail.set(false);
        }
    }

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    @Autowired
    private OutboxRepository outboxRepository;

    @Autowired
    private OutboxRelay outboxRelay;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StubNotificationPublisher publisher;

    @BeforeEach
    void setUp() {
        outboxRepository.deleteAll();
        publisher.reset();
    }

    @Test
    void publishesPendingRowAndNullsPayloadOnSuccess() {
        NotificationRequested event = NotificationRequested.of(
                NotificationType.EMAIL_VERIFICATION,
                "user@example.com",
                "ar",
                Map.of("token", "secret-token")
        );
        outboxRepository.save(OutboxEntry.pending(
                event.eventId(),
                "NotificationRequested",
                "email.email_verification",
                objectMapper.convertValue(event, MAP_TYPE)
        ));

        outboxRelay.drainOnce();
        outboxRelay.drainOnce(); // second run must not double-publish

        assertThat(publisher.published).hasSize(1);
        assertThat(publisher.published.getFirst().eventId()).isEqualTo(event.eventId());

        OutboxEntry updated = outboxRepository.findById(event.eventId()).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(OutboxEntry.STATUS_SENT);
        assertThat(updated.getPayload()).isNull();
        assertThat(updated.getSentAt()).isNotNull();
    }

    @Test
    void appliesBackoffAndMarksDeadAfterMaxAttempts() {
        publisher.shouldFail.set(true);
        NotificationRequested event = NotificationRequested.of(
                NotificationType.PASSWORD_RESET,
                "user@example.com",
                "en",
                Map.of("token", "reset-tok")
        );
        OutboxEntry entry = OutboxEntry.pending(
                event.eventId(),
                "NotificationRequested",
                "email.password_reset",
                objectMapper.convertValue(event, MAP_TYPE)
        );
        // Simulate 5 prior failed attempts so the next failure reaches max-attempts (6)
        for (int i = 0; i < 5; i++) {
            entry.markFailed("err-" + i, Instant.now().minusSeconds(1), false);
        }
        outboxRepository.save(entry);

        outboxRelay.drainOnce();

        OutboxEntry dead = outboxRepository.findById(event.eventId()).orElseThrow();
        assertThat(dead.getStatus()).isEqualTo(OutboxEntry.STATUS_DEAD);
        assertThat(dead.getAttempts()).isEqualTo(6);
        assertThat(dead.getLastError()).contains("Broker unavailable");
    }

    @Test
    void backoffGrowsExponentiallyAndCapsAtThirtyMinutes() {
        assertThat(OutboxRelay.backoff(0).getSeconds()).isEqualTo(30);
        assertThat(OutboxRelay.backoff(1).getSeconds()).isEqualTo(60);
        assertThat(OutboxRelay.backoff(2).getSeconds()).isEqualTo(120);
        assertThat(OutboxRelay.backoff(10).getSeconds()).isEqualTo(1800);
    }
}
