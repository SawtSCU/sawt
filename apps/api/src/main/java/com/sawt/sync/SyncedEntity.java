package com.sawt.sync;

import jakarta.persistence.Column;
import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * Shared sync metadata columns for all Phase 2 PowerSync-replicated tables.
 */
@MappedSuperclass
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public abstract class SyncedEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "client_updated_at", nullable = false)
    private Instant clientUpdatedAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "last_modified_device_id", nullable = false)
    private UUID lastModifiedDeviceId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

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

    boolean isDeleted() { return deletedAt != null; }
}
