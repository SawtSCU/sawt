package com.sawt.common.notification;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Component
class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final long MAX_BACKOFF_SECONDS = 1800L;

    private final OutboxRepository outboxRepository;
    private final ObjectProvider<NotificationPublisher> publisherProvider;
    private final NotificationProperties properties;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final Counter sentCounter;
    private final Counter failedCounter;

    OutboxRelay(
            OutboxRepository outboxRepository,
            ObjectProvider<NotificationPublisher> publisherProvider,
            NotificationProperties properties,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this.outboxRepository = outboxRepository;
        this.publisherProvider = publisherProvider;
        this.properties = properties;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.sentCounter = meterRegistry.counter("notification.outbox.sent");
        this.failedCounter = meterRegistry.counter("notification.outbox.failed");
    }

    @Scheduled(fixedDelayString = "${sawt.notification.relay-interval:5s}")
    void scheduledDrain() {
        if (!properties.relayEnabled()) {
            return;
        }
        drainOnce();
    }

    void drainOnce() {
        NotificationPublisher publisher = publisherProvider.getIfAvailable();
        if (publisher == null) {
            return;
        }
        transactionTemplate.executeWithoutResult(status -> {
            List<OutboxEntry> due = outboxRepository.lockDueBatch(Instant.now(), properties.batchSize());
            for (OutboxEntry entry : due) {
                try {
                    NotificationRequested event = objectMapper.readValue(
                            entry.getPayload(), NotificationRequested.class);
                    publisher.publish(event);
                    entry.markSent();
                    sentCounter.increment();
                } catch (Exception ex) {
                    boolean dead = entry.getAttempts() + 1 >= properties.maxAttempts();
                    Instant nextAttempt = Instant.now().plus(backoff(entry.getAttempts()));
                    entry.markFailed(ex.getMessage(), nextAttempt, dead);
                    failedCounter.increment();
                    if (dead) {
                        log.error("Outbox event {} marked DEAD after {} attempts: {}",
                                entry.getId(), properties.maxAttempts(), ex.getMessage());
                    } else {
                        log.warn("Outbox event {} publish attempt {} failed, retrying at {}: {}",
                                entry.getId(), entry.getAttempts(), nextAttempt, ex.getMessage());
                    }
                }
            }
        });
    }

    static Duration backoff(int completedAttempts) {
        int shift = Math.min(Math.max(completedAttempts, 0), 10);
        long seconds = Math.min(30L << shift, MAX_BACKOFF_SECONDS);
        return Duration.ofSeconds(seconds);
    }
}
