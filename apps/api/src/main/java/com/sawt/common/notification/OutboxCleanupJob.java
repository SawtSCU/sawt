package com.sawt.common.notification;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;

/**
 * Scheduled maintenance job that periodically purges aged entries from the {@code event_outbox} table.
 * <p>
 * Enforces bounded retention policies to maintain optimal table performance:
 * <ul>
 *   <li>{@code SENT} entries: retained for 7 days to facilitate operational audits and troubleshooting.</li>
 *   <li>{@code DEAD} entries: retained for 24 hours after exhaustion of retries to allow administrator triage.</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class OutboxCleanupJob {

    /** Retention period for successfully processed outbox records. */
    private static final Duration SENT_RETENTION = Duration.ofDays(7);

    /** Retention period for permanently failed/exhausted outbox records. */
    private static final Duration DEAD_RETENTION = Duration.ofHours(24);

    private final OutboxRepository outboxRepository;

    /**
     * Executes the hourly cleanup process within a single database transaction.
     */
    @Scheduled(cron = "0 0 * * * *")
    @Transactional
    void cleanup() {
        Instant now = Instant.now();
        int sentPurged = purgeSentBefore(now.minus(SENT_RETENTION));
        int deadPurged = purgeDeadBefore(now.minus(DEAD_RETENTION));
        if (sentPurged > 0 || deadPurged > 0) {
            log.info("Outbox cleanup purged {} SENT and {} DEAD entries", sentPurged, deadPurged);
        }
    }

    /**
     * Deletes sent entries older than the provided cutoff timestamp.
     *
     * @param cutoff earliest timestamp to preserve
     * @return count of deleted records
     */
    int purgeSentBefore(Instant cutoff) {
        return outboxRepository.purgeSent(cutoff);
    }

    /**
     * Deletes dead entries created before the provided cutoff timestamp.
     *
     * @param cutoff earliest timestamp to preserve
     * @return count of deleted records
     */
    int purgeDeadBefore(Instant cutoff) {
        return outboxRepository.purgeDead(cutoff);
    }
}
