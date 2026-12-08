package com.sawt.sync;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "favorite_phrases")
class FavoritePhrase extends SyncedEntity {

    @Column(name = "group_id")
    private UUID groupId;

    @Column(name = "text", nullable = false, length = 500)
    private String text;

    @Column(name = "quick_call", nullable = false)
    private boolean quickCall;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    protected FavoritePhrase() {}

    FavoritePhrase(
            UUID id,
            UUID userId,
            UUID groupId,
            String text,
            boolean quickCall,
            int sortOrder,
            Instant clientUpdatedAt,
            UUID deviceId,
            Instant serverNow
    ) {
        initNew(id, userId, clientUpdatedAt, deviceId, serverNow);
        this.groupId = groupId;
        this.text = text;
        this.quickCall = quickCall;
        this.sortOrder = sortOrder;
    }

    void updateLive(UUID groupId, String text, boolean quickCall, int sortOrder, Instant clientUpdatedAt, UUID deviceId, Instant serverNow) {
        touchLive(clientUpdatedAt, deviceId, serverNow);
        this.groupId = groupId;
        this.text = text;
        this.quickCall = quickCall;
        this.sortOrder = sortOrder;
    }

    UUID getGroupId() { return groupId; }
    String getText() { return text; }
    boolean isQuickCall() { return quickCall; }
    int getSortOrder() { return sortOrder; }
}
