package com.sawt.common.security;

import java.util.UUID;

/**
 * Functional port allowing {@link ActiveUserFilter} to verify whether the subject of an
 * otherwise valid JWT still exists and is {@code ACTIVE} (not {@code PENDING_DELETION} or erased)
 * without coupling {@code com.sawt.common.security} to {@code com.sawt.user}.
 */
@FunctionalInterface
public interface ActiveUserChecker {

    /**
     * Returns {@code true} if the user exists and is allowed to access authenticated endpoints.
     */
    boolean isActive(UUID userId);
}
