package com.sawt.common.notification;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Versioned integration event published when a transactional notification is requested.
 */
public record NotificationRequested(
        UUID eventId,
        int schemaVersion,
        NotificationType type,
        String to,
        String locale,
        Map<String, String> params,
        Instant occurredAt
) {
    public static final int CURRENT_SCHEMA_VERSION = 1;

    public NotificationRequested {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(to, "to must not be null");
        locale = (locale == null || locale.isBlank()) ? "en" : locale;
        params = params == null ? Map.of() : Map.copyOf(params);
        occurredAt = occurredAt == null ? Instant.now() : occurredAt;
    }

    public static NotificationRequested of(
            NotificationType type,
            String to,
            String locale,
            Map<String, String> params
    ) {
        return new NotificationRequested(
                UUID.randomUUID(),
                CURRENT_SCHEMA_VERSION,
                type,
                to,
                locale,
                params,
                Instant.now()
        );
    }
}
