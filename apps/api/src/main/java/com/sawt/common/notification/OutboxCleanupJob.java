package com.sawt.common.notification;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;

@Slf4j
@Component
class OutboxCleanupJob {

    private static final Duration SENT_RETENTION = Duration.ofDays(7);
    private static final Duration DEAD_RETENTION = Duration.ofHours(24);

    private final OutboxRepository outboxRepository;

    OutboxCleanupJob(OutboxRepository outboxRepository) {
        this.outboxRepository = outboxRepository;
    }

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

    int purgeSentBefore(Instant cutoff) {
        return outboxRepository.purgeSent(cutoff);
    }

    int purgeDeadBefore(Instant cutoff) {
        return outboxRepository.purgeDead(cutoff);
    }
}
