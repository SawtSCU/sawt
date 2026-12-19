package com.sawt.account.steps;

import com.sawt.account.spi.ErasureStep;
import com.sawt.user.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Final erasure step: hard-deletes the {@code users} row in PostgreSQL.
 * {@code ON DELETE CASCADE} removes every Phase 1 and Phase 2 user-owned row (live and tombstones),
 * while {@code audit_log.user_id} is set to {@code NULL}.
 */
@Component
@Order(1000)
@RequiredArgsConstructor
class PostgresUserErasureStep implements ErasureStep {

    private final UserService userService;

    @Override
    public String name() {
        return "postgres";
    }

    @Override
    public void execute(UUID userId) {
        userService.hardDeleteUser(userId);
    }
}
