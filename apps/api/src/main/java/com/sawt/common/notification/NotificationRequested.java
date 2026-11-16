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
 * @param type semantic notification category determining routing key and template
 * @param to destination recipient address (e.g. email address)
 * @param locale BCP 47 language code or locale string (e.g. "ar", "en") for template localization
 * @param params template variable key-value pairs (e.g. OTP code, user name)
 * @param occurredAt timestamp when the event was originally created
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
     * Convenience factory method initializing a new {@link NotificationRequested} event with
     * a generated UUID, current schema version, and current timestamp.
     *
     * @param type notification category
     * @param to recipient email address
     * @param locale preferred language code (falls back to "en" if null/blank)
     * @param params key-value variables to populate the message template
     * @return initialized event ready for outbox publication
     */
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
