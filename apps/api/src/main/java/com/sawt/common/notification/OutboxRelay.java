package com.sawt.common.notification;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Background worker responsible for draining pending entries from the {@code event_outbox} table
 * and dispatching them to the message broker.
 * <p>
 * Operates in batches using row-level locking ({@code FOR UPDATE SKIP LOCKED}) to safely support
 * horizontal scalability across multiple application instances without race conditions or duplicate deliveries.
 * Tracks delivery metrics via Micrometer and schedules retries using exponential backoff.
 */
@Slf4j
@Component
class OutboxRelay {

    /** Maximum backoff duration between retry attempts (30 minutes). */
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

    /**
     * Periodic scheduled trigger that initiates an outbox drain pass if relaying is enabled.
     */
    @Scheduled(fixedDelayString = "${sawt.notification.relay-interval:5s}")
    void scheduledDrain() {
        if (!properties.relayEnabled()) {
            return;
        }
        drainOnce();
    }

    /**
     * Executes a single transactional pass to drain due outbox entries.
     * <p>
     * Obtains exclusive locks on due pending entries using {@code FOR UPDATE SKIP LOCKED},
     * transmits each event to the message broker, and marks entries as {@code SENT} or {@code FAILED}/{@code DEAD}.
     */
    void drainOnce() {
        NotificationPublisher publisher = publisherProvider.getIfAvailable();
        if (publisher == null) {
            return;
        }
        // Execute batch processing within an explicit transaction boundary so row locks are held until commit
        transactionTemplate.executeWithoutResult(status -> {
            List<OutboxEntry> due = outboxRepository.lockDueBatch(Instant.now(), properties.batchSize());
            for (OutboxEntry entry : due) {
                try {
                    NotificationRequested event = objectMapper.convertValue(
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

    /**
     * Computes exponential backoff for retrying failed outbox dispatches: {@code min(30s * 2^attempts, 1800s)}.
     *
     * @param completedAttempts number of previously failed attempts
     * @return duration to wait before the next attempt
     */
    static Duration backoff(int completedAttempts) {
        // Clamp shift exponent to 10 (2^10 = 1024) to prevent integer arithmetic overflow
        int shift = Math.min(Math.max(completedAttempts, 0), 10);
        long seconds = Math.min(30L << shift, MAX_BACKOFF_SECONDS);
        return Duration.ofSeconds(seconds);
    }
}
