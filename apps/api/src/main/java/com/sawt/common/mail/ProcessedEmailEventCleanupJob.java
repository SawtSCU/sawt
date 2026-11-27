package com.sawt.common.mail;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;

/**
 * Scheduled maintenance job that periodically purges aged records from {@code processed_email_events}.
 * <p>
 * Retains deduplication markers for 7 days (aligned with {@code event_outbox} sent retention)
 * to keep the table bounded while covering delayed broker redeliveries.
 */
@Slf4j
@Component
class ProcessedEmailEventCleanupJob {

    /** Retention window for processed email event markers. */
    private static final Duration RETENTION = Duration.ofDays(7);

    private final ProcessedEmailEventRepository repository;

    ProcessedEmailEventCleanupJob(ProcessedEmailEventRepository repository) {
        this.repository = repository;
    }

    /**
     * Executes hourly cleanup of expired deduplication markers within a single transaction.
     */
    @Scheduled(cron = "0 0 * * * *")
    @Transactional
    void cleanup() {
        int purged = purgeBefore(Instant.now().minus(RETENTION));
        if (purged > 0) {
            log.info("Processed email events cleanup purged {} entries", purged);
        }
    }

    /**
     * Deletes deduplication records recorded before the given cutoff timestamp.
     *
     * @param cutoff earliest timestamp to preserve
     * @return count of deleted records
     */
    int purgeBefore(Instant cutoff) {
        return repository.purgeBefore(cutoff);
    }
}
