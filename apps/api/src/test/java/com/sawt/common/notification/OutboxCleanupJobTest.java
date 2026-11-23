package com.sawt.common.notification;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class OutboxCleanupJobTest {

    @Autowired
    private OutboxRepository outboxRepository;

    @Autowired
    private OutboxCleanupJob cleanupJob;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void setUp() {
        outboxRepository.deleteAll();
    }

    @Test
    void purgesSentAndDeadEntriesOlderThanCutoff() {
        OutboxEntry sent = OutboxEntry.pending(UUID.randomUUID(), "NotificationRequested", "email.test", Map.of());
        sent.markSent();
        outboxRepository.save(sent);

        OutboxEntry dead = OutboxEntry.pending(UUID.randomUUID(), "NotificationRequested", "email.test", Map.of());
        dead.markFailed("boom", Instant.now(), true);
        outboxRepository.save(dead);

        OutboxEntry pending = OutboxEntry.pending(UUID.randomUUID(), "NotificationRequested", "email.test", Map.of());
        outboxRepository.save(pending);

        Instant futureCutoff = Instant.now().plus(1, ChronoUnit.HOURS);
        transactionTemplate.executeWithoutResult(status -> {
            assertThat(cleanupJob.purgeSentBefore(futureCutoff)).isEqualTo(1);
            assertThat(cleanupJob.purgeDeadBefore(futureCutoff)).isEqualTo(1);
        });

        assertThat(outboxRepository.findById(sent.getId())).isEmpty();
        assertThat(outboxRepository.findById(dead.getId())).isEmpty();
        assertThat(outboxRepository.findById(pending.getId())).isPresent();
    }
}
