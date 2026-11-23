package com.sawt.common.notification;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * JPA entity representing a record in the {@code event_outbox} table for the Transactional Outbox pattern.
 * <p>
 * Ensures at-least-once message delivery by persisting integration events into the database
 * within the caller's business transaction. A background relay asynchronously reads pending records,
 * dispatches them to the message broker, and marks them as sent or failed.
 */
@Entity
@Table(name = "event_outbox")
class OutboxEntry {

    /** Event is awaiting relay dispatch to the broker. */
    static final String STATUS_PENDING = "PENDING";

    /** Event was successfully published and confirmed by the broker. */
    static final String STATUS_SENT = "SENT";

    /** Event exceeded the maximum retry attempts and requires manual inspection. */
    static final String STATUS_DEAD = "DEAD";

    @Id
    private UUID id;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(name = "routing_key", nullable = false, length = 128)
    private String routingKey;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", columnDefinition = "jsonb")
    private Map<String, Object> payload;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "sent_at")
    private Instant sentAt;

    protected OutboxEntry() {
    }

    private OutboxEntry(UUID id, String eventType, String routingKey, Map<String, Object> payload, Instant now) {
        this.id = id;
        this.eventType = eventType;
        this.routingKey = routingKey;
        this.payload = payload;
        this.status = STATUS_PENDING;
        this.attempts = 0;
        // Subtract a small buffer (100ms) so the record is immediately eligible for relay polling
        this.nextAttemptAt = now.minusMillis(100);
        this.createdAt = now;
    }

    /**
     * Creates a new pending outbox entry ready to be persisted in the caller transaction.
     *
     * @param id event correlation UUID
     * @param eventType name of the integration event type
     * @param routingKey broker routing key (e.g. {@code email.email_verification})
     * @param payload JSON payload map
     * @return newly initialized pending outbox entry
     */
    static OutboxEntry pending(UUID id, String eventType, String routingKey, Map<String, Object> payload) {
        return new OutboxEntry(id, eventType, routingKey, payload, Instant.now());
    }

    /**
     * Marks the outbox entry as successfully dispatched.
     * <p>
     * Clears the JSON payload and previous error to reclaim database storage space while
     * retaining the row metadata for audit trail and retention cleanup.
     */
    void markSent() {
        this.status = STATUS_SENT;
        this.payload = null;
        this.lastError = null;
        this.sentAt = Instant.now();
    }

    /**
     * Records a failed delivery attempt, updating retry schedule and transitioning to DEAD if exhausted.
     *
     * @param error error message or exception description
     * @param nextAttemptAt timestamp when the relay should next attempt transmission
     * @param dead {@code true} if max retry threshold has been reached, permanently transitioning to DEAD
     */
    void markFailed(String error, Instant nextAttemptAt, boolean dead) {
        this.attempts += 1;
        this.lastError = truncateError(error);
        this.nextAttemptAt = nextAttemptAt;
        this.status = dead ? STATUS_DEAD : STATUS_PENDING;
    }

    /**
     * Truncates error messages to a safe limit to avoid database column overflows.
     */
    private static String truncateError(String error) {
        if (error == null) {
            return null;
        }
        return error.length() > 2000 ? error.substring(0, 2000) : error;
    }

    UUID getId() {
        return id;
    }

    String getEventType() {
        return eventType;
    }

    String getRoutingKey() {
        return routingKey;
    }

    Map<String, Object> getPayload() {
        return payload;
    }

    String getStatus() {
        return status;
    }

    int getAttempts() {
        return attempts;
    }

    Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    String getLastError() {
        return lastError;
    }

    Instant getCreatedAt() {
        return createdAt;
    }

    Instant getSentAt() {
        return sentAt;
    }
}
