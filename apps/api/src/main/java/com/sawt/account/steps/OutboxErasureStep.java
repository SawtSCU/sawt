package com.sawt.account.steps;

import com.sawt.account.spi.ErasureStep;
import com.sawt.common.notification.OutboxCancellationService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Cancels any remaining {@code PENDING} outbox notifications tagged with the erased user's ID. */
@Component
@Order(10)
@RequiredArgsConstructor
class OutboxErasureStep implements ErasureStep {

    private final OutboxCancellationService outboxCancellationService;

    @Override
    public String name() {
        return "outbox";
    }

    @Override
    public void execute(UUID userId) {
        outboxCancellationService.cancelPendingForUser(userId);
    }
}
