package com.sawt.account.spi;

import java.util.UUID;

/**
 * Extension point for idempotent account-erasure cleanup steps executed in Spring {@code @Order}
 * sequence by the purge pipeline. Adding a new storage cleanup requires only registering another
 * {@link ErasureStep} bean (Open-Closed Principle).
 */
public interface ErasureStep {

    /** Short identifier stored as the key in {@code erasure_requests.steps} JSONB. */
    String name();

    /**
     * Permanently removes or revokes the given user's data in this store.
     * Implementations MUST be idempotent so failed erasures can be retried safely.
     */
    void execute(UUID userId);
}
