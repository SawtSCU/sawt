package com.sawt.sync;

import jakarta.persistence.Column;
import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;

import java.time.Instant;
import java.util.UUID;

/**
 * Shared sync metadata columns for all Phase 2 PowerSync-replicated tables.
 */
@MappedSuperclass
abstract class SyncedEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "client_updated_at", nullable = false)
    private Instant clientUpdatedAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Column(name = "last_modified_device_id", nullable = false)
    private UUID lastModifiedDeviceId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected SyncedEntity() {}

    protected void initNew(UUID id, UUID userId, Instant clientUpdatedAt, UUID deviceId, Instant serverNow) {
        this.id = id;
        this.userId = userId;
        this.clientUpdatedAt = clientUpdatedAt;
        this.lastModifiedDeviceId = deviceId;
        this.createdAt = serverNow;
        this.updatedAt = serverNow;
    }

    protected void touchLive(Instant clientUpdatedAt, UUID deviceId, Instant serverNow) {
        this.clientUpdatedAt = clientUpdatedAt;
        this.lastModifiedDeviceId = deviceId;
        this.deletedAt = null;
        this.updatedAt = serverNow;
    }

    protected void markTombstone(Instant clientUpdatedAt, UUID deviceId, Instant serverNow) {
        this.clientUpdatedAt = clientUpdatedAt;
        this.lastModifiedDeviceId = deviceId;
        this.deletedAt = serverNow;
        this.updatedAt = serverNow;
    }

    UUID getId() { return id; }
    UUID getUserId() { return userId; }
    Instant getClientUpdatedAt() { return clientUpdatedAt; }
    Instant getDeletedAt() { return deletedAt; }
    UUID getLastModifiedDeviceId() { return lastModifiedDeviceId; }
    Instant getCreatedAt() { return createdAt; }
    Instant getUpdatedAt() { return updatedAt; }

    boolean isDeleted() { return deletedAt != null; }
}
