package com.sawt.common.mail;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * JPA entity recording notification event IDs claimed by {@link EmailNotificationConsumer}
 * to guarantee idempotent email delivery across multiple application instances.
 */
@Entity
@Table(name = "processed_email_events")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class ProcessedEmailEvent {

    @Id
    @Column(name = "event_id", nullable = false, updatable = false)
    private UUID eventId;

    @Column(name = "processed_at", nullable = false, updatable = false)
    private Instant processedAt;

    ProcessedEmailEvent(UUID eventId, Instant processedAt) {
        this.eventId = eventId;
        this.processedAt = processedAt;
    }
}
