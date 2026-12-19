package com.sawt.account;

import com.sawt.user.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Scheduled background worker that permanently purges {@code PENDING_DELETION} accounts whose
 * grace period has elapsed, and retries {@code FAILED} or stale {@code IN_PROGRESS} erasure requests.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AccountErasurePurgeJob {

    private final ErasureProperties properties;
    private final UserService userService;
    private final ErasureRequestRepository erasureRequestRepository;
    private final ErasureService erasureService;
    private final TransactionTemplate transactionTemplate;

    @Scheduled(fixedDelayString = "${sawt.account.erasure.purge-interval:15m}")
    public void scheduledRun() {
        if (!properties.purgeEnabled()) {
            return;
        }
        runPurgeBatch();
    }

    /**
     * Claims and processes one batch of retryable erasure requests and due {@code PENDING_DELETION}
     * accounts. Public so integration tests can invoke it deterministically.
     */
    public void runPurgeBatch() {
        Instant now = Instant.now();
        int batchSize = properties.batchSize();
        Instant staleCutoff = now.minus(properties.staleInProgressThreshold());

        List<UUID> retryableIds = transactionTemplate.execute(
                status -> erasureRequestRepository.lockRetryableBatch(staleCutoff, batchSize)
        );
        if (retryableIds != null) {
            for (UUID requestId : retryableIds) {
                log.info("Retrying erasure request {}", requestId);
                erasureService.executePurgeForRequest(requestId);
            }
        }

        List<UUID> dueUserIds = transactionTemplate.execute(
                status -> userService.lockDuePendingDeletionUserIds(now, batchSize)
        );
        if (dueUserIds != null) {
            for (UUID userId : dueUserIds) {
                log.info("Purging due pending-deletion user {}", userId);
                erasureService.executePurgeForUser(userId);
            }
        }
    }
}
