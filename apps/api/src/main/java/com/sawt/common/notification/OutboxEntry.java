package com.sawt.common.notification;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "event_outbox")
class OutboxEntry {

    static final String STATUS_PENDING = "PENDING";
    static final String STATUS_SENT = "SENT";
    static final String STATUS_DEAD = "DEAD";

    @Id
    private UUID id;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(name = "routing_key", nullable = false, length = 128)
    private String routingKey;

    @Column(name = "payload", columnDefinition = "TEXT")
    private String payload;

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

    private OutboxEntry(UUID id, String eventType, String routingKey, String payload, Instant now) {
        this.id = id;
        this.eventType = eventType;
        this.routingKey = routingKey;
        this.payload = payload;
        this.status = STATUS_PENDING;
        this.attempts = 0;
        this.nextAttemptAt = now.minusMillis(100);
        this.createdAt = now;
    }

    static OutboxEntry pending(UUID id, String eventType, String routingKey, String payload) {
        return new OutboxEntry(id, eventType, routingKey, payload, Instant.now());
    }

    void markSent() {
        this.status = STATUS_SENT;
        this.payload = null;
        this.lastError = null;
        this.sentAt = Instant.now();
    }

    void markFailed(String error, Instant nextAttemptAt, boolean dead) {
        this.attempts += 1;
        this.lastError = truncateError(error);
        this.nextAttemptAt = nextAttemptAt;
        this.status = dead ? STATUS_DEAD : STATUS_PENDING;
    }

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

    String getPayload() {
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
