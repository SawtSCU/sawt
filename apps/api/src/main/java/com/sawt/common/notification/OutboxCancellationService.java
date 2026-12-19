package com.sawt.common.notification;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Public facade allowing domain slices (such as {@code com.sawt.account}) to cancel
 * still-pending outbox notifications for a user without accessing {@link OutboxRepository}.
 */
@Service
@RequiredArgsConstructor
public class OutboxCancellationService {

    private final OutboxRepository outboxRepository;

    /**
     * Marks all {@code PENDING} outbox rows tagged with {@code userId} as {@code DEAD}
     * and nulls their JSON payloads. Idempotent across retries.
     *
     * @param userId owning user ID whose pending notifications should be cancelled
     * @return number of cancelled rows
     */
    @Transactional
    public int cancelPendingForUser(UUID userId) {
        return outboxRepository.cancelPendingForUser(userId);
    }
}
