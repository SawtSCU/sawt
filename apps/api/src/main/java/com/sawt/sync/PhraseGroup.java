package com.sawt.sync;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "phrase_groups")
class PhraseGroup extends SyncedEntity {

    @Column(name = "name", nullable = false, length = 80)
    private String name;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    protected PhraseGroup() {}

    PhraseGroup(UUID id, UUID userId, String name, int sortOrder, Instant clientUpdatedAt, UUID deviceId, Instant serverNow) {
        initNew(id, userId, clientUpdatedAt, deviceId, serverNow);
        this.name = name;
        this.sortOrder = sortOrder;
    }

    void updateLive(String name, int sortOrder, Instant clientUpdatedAt, UUID deviceId, Instant serverNow) {
        touchLive(clientUpdatedAt, deviceId, serverNow);
        this.name = name;
        this.sortOrder = sortOrder;
    }

    String getName() { return name; }
    int getSortOrder() { return sortOrder; }
}
