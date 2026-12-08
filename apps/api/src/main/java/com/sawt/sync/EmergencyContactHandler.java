package com.sawt.sync;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

@Component
class EmergencyContactHandler extends AbstractSyncEntityHandler<EmergencyContact> {

    private static final int MAX_LIVE_CONTACTS = 10;

    private final EmergencyContactRepository repository;

    EmergencyContactHandler(EmergencyContactRepository repository, LwwResolver lwwResolver) {
        super(repository, lwwResolver);
        this.repository = repository;
    }

    @Override
    public String entityName() {
        return "emergency_contacts";
    }

    @Override
    protected int liveCap() {
        return MAX_LIVE_CONTACTS;
    }

    @Override
    protected long countLive(UUID userId) {
        return repository.countByUserIdAndDeletedAtIsNull(userId);
    }

    @Override
    protected EmergencyContact newLive(UUID id, UUID userId, JsonNode data, Instant clampedTs, UUID deviceId, Instant serverNow) {
        String name = requireText(data, "name", 1, 120);
        String phone = requireText(data, "phone", 1, 32);
        int priority = optionalInt(data, "priority", 0);
        return new EmergencyContact(id, userId, name, phone, priority, clampedTs, deviceId, serverNow);
    }

    @Override
    protected void updateLive(EmergencyContact existing, JsonNode data, Instant clampedTs, UUID deviceId, Instant serverNow) {
        String name = requireText(data, "name", 1, 120);
        String phone = requireText(data, "phone", 1, 32);
        int priority = optionalInt(data, "priority", 0);
        existing.updateLive(name, phone, priority, clampedTs, deviceId, serverNow);
    }

    @Override
    protected EmergencyContact newTombstone(UUID id, UUID userId, Instant clampedTs, UUID deviceId, Instant serverNow) {
        EmergencyContact contact = new EmergencyContact(id, userId, null, null, 0, clampedTs, deviceId, serverNow);
        contact.markTombstone(clampedTs, deviceId, serverNow);
        return contact;
    }
}
