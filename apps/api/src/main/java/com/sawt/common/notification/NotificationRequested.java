package com.sawt.common.notification;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Versioned integration event published across application boundaries whenever a transactional
 * notification (such as an email) is requested.
 * <p>
 * This event is serialized and persisted into the {@code event_outbox} table within the caller's
 * database transaction before being dispatched asynchronously to the message broker.
 *
 * @param eventId unique identifier of the event, used for deduplication across the pipeline
 * @param schemaVersion integer version of this event payload schema (currently 1)
 * @param userId optional owning user ID stored on {@code event_outbox.user_id} so pending emails
 *               can be cancelled on account deletion (null for post-erasure or user-independent mail)
 * @param type semantic notification category determining routing key and template
 * @param to destination recipient address (e.g. email address)
 * @param locale BCP 47 language code or locale string (e.g. "ar", "en") for template localization
 * @param params template variable key-value pairs (e.g. OTP code, user name)
 * @param occurredAt timestamp when the event was originally created
 */
public record NotificationRequested(
        UUID eventId,
        int schemaVersion,
        UUID userId,
        NotificationType type,
        String to,
        String locale,
        Map<String, String> params,
        Instant occurredAt
) {
    /** Current schema version for serialization compatibility and contract evolution. */
    public static final int CURRENT_SCHEMA_VERSION = 1;

    /**
     * Compact constructor validating mandatory fields, enforcing defensive copies of parameters,
     * and establishing sensible defaults for optional fields.
     */
    public NotificationRequested {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(to, "to must not be null");
        locale = (locale == null || locale.isBlank()) ? "en" : locale;
        params = params == null ? Map.of() : Map.copyOf(params);
        occurredAt = occurredAt == null ? Instant.now() : occurredAt;
    }

    /**
     * Convenience factory method initializing a new {@link NotificationRequested} event without
     * a {@code userId} (e.g. deletion lifecycle emails that must not be cancelled by user cleanup).
     */
    public static NotificationRequested of(
            NotificationType type,
            String to,
            String locale,
            Map<String, String> params
    ) {
        return forUser(null, type, to, locale, params);
    }

    /**
     * Convenience factory method initializing a new {@link NotificationRequested} event tagged
     * with the owning {@code userId} so it can be cancelled if the user requests account deletion.
     */
    public static NotificationRequested forUser(
            UUID userId,
            NotificationType type,
            String to,
            String locale,
            Map<String, String> params
    ) {
        return new NotificationRequested(
                UUID.randomUUID(),
                CURRENT_SCHEMA_VERSION,
                userId,
                type,
                to,
                locale,
                params,
                Instant.now()
        );
    }
}
