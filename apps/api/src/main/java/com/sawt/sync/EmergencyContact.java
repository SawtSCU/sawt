package com.sawt.sync;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "emergency_contacts")
class EmergencyContact extends SyncedEntity {

    @Column(name = "name", length = 120)
    private String name;

    @Column(name = "phone", length = 32)
    private String phone;

    @Column(name = "priority", nullable = false)
    private int priority;

    protected EmergencyContact() {}

    EmergencyContact(
            UUID id,
            UUID userId,
            String name,
            String phone,
            int priority,
            Instant clientUpdatedAt,
            UUID deviceId,
            Instant serverNow
    ) {
        initNew(id, userId, clientUpdatedAt, deviceId, serverNow);
        this.name = name;
        this.phone = phone;
        this.priority = priority;
    }

    void updateLive(String name, String phone, int priority, Instant clientUpdatedAt, UUID deviceId, Instant serverNow) {
        touchLive(clientUpdatedAt, deviceId, serverNow);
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

    String getName() { return name; }
    String getPhone() { return phone; }
    int getPriority() { return priority; }
}
