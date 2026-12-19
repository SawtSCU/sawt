package com.sawt.sync.favoritephrase;

import com.sawt.sync.SyncedEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

import java.util.UUID;

@Entity
@Table(name = "favorite_phrases")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class FavoritePhrase extends SyncedEntity {

    @Column(name = "group_id")
    private UUID groupId;

    @Column(name = "text", nullable = false, length = 500)
    private String text;

    @Column(name = "quick_call", nullable = false)
    private boolean quickCall;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    void applyFields(UUID groupId, String text, boolean quickCall, int sortOrder) {
        this.groupId = groupId;
        this.text = text;
        this.quickCall = quickCall;
        this.sortOrder = sortOrder;
    }
}
