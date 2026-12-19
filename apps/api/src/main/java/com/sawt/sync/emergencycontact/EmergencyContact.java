package com.sawt.sync.emergencycontact;

import com.sawt.sync.SyncedEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "emergency_contacts")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class EmergencyContact extends SyncedEntity {

    @Column(name = "name", length = 120)
    private String name;

    @Column(name = "phone", length = 32)
    private String phone;

    @Column(name = "priority", nullable = false)
    private int priority;

    void applyFields(String name, String phone, int priority) {
        this.name = name;
        this.phone = phone;
        this.priority = priority;
    }

    @Override
    protected void markTombstone(Instant clientUpdatedAt, UUID deviceId, Instant serverNow) {
        super.markTombstone(clientUpdatedAt, deviceId, serverNow);
        // Satisfy ck_emergency_contacts_live: zero caregiver PII retained on tombstones
        this.name = null;
        this.phone = null;
    }
}
