package com.sawt.sync.phrasegroup;

import com.sawt.sync.SyncedEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "phrase_groups")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class PhraseGroup extends SyncedEntity {

    @Column(name = "name", nullable = false, length = 80)
    private String name;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    void applyFields(String name, int sortOrder) {
        this.name = name;
        this.sortOrder = sortOrder;
    }
}
