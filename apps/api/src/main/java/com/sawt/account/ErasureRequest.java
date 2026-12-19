package com.sawt.account;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Append-only deletion ledger entity mapped to {@code erasure_requests}.
 * Intentionally carries no FK to {@code users} and zero PII so completed records outlive
 * hard-deleted accounts as GDPR proof and a replay list after database backup restores.
 */
@Entity
@Table(name = "erasure_requests")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class ErasureRequest {

    @Getter(AccessLevel.PACKAGE)
    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "user_ref", nullable = false, updatable = false)
    private UUID userRef;

    @Getter(AccessLevel.PACKAGE)
    @Enumerated(EnumType.STRING)
    @Column(name = "requested_by", nullable = false, length = 16)
    private ErasureActor requestedBy;

    @Getter(AccessLevel.PACKAGE)
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private ErasureRequestStatus status;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "delete_after", nullable = false)
    private Instant deleteAfter;

    @Getter(AccessLevel.PACKAGE)
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "steps", nullable = false, columnDefinition = "jsonb")
    private Map<String, String> steps;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "failure_reason", columnDefinition = "TEXT")
    private String failureReason;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "requested_at", nullable = false, updatable = false)
    private Instant requestedAt;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "started_at")
    private Instant startedAt;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "completed_at")
    private Instant completedAt;

    static ErasureRequest schedule(UUID userRef, ErasureActor actor, Instant deleteAfter, Instant now) {
        ErasureRequest req = new ErasureRequest();
        req.id = UUID.randomUUID();
        req.userRef = userRef;
        req.requestedBy = actor;
        req.status = ErasureRequestStatus.SCHEDULED;
        req.deleteAfter = deleteAfter;
        req.steps = Map.of();
        req.requestedAt = now;
        return req;
    }

    void markCancelled() {
        this.status = ErasureRequestStatus.CANCELLED;
        this.failureReason = null;
    }

    void markInProgress(Instant now) {
        this.status = ErasureRequestStatus.IN_PROGRESS;
        this.startedAt = now;
        this.failureReason = null;
    }

    void markCompleted(Map<String, String> stepResults, Instant now) {
        this.status = ErasureRequestStatus.COMPLETED;
        this.steps = Map.copyOf(stepResults);
        this.failureReason = null;
        this.completedAt = now;
    }

    void markFailed(Map<String, String> stepResults, String reason) {
        this.status = ErasureRequestStatus.FAILED;
        this.steps = Map.copyOf(stepResults);
        this.failureReason = reason;
    }
}
