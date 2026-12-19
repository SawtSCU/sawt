package com.sawt.sync.emergencycontact;

import com.sawt.sync.AbstractSyncEntityHandler;
import com.sawt.sync.LwwResolver;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
class EmergencyContactHandler extends AbstractSyncEntityHandler<EmergencyContact> {

    private static final int MAX_LIVE_CONTACTS = 10;

    EmergencyContactHandler(EmergencyContactRepository repository, LwwResolver lwwResolver) {
        super(repository, lwwResolver);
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
    protected EmergencyContact newEmpty() {
        return new EmergencyContact();
    }

    @Override
    protected void applyData(EmergencyContact entity, JsonNode data) {
        String name = requireText(data, "name", 1, 120);
        String phone = requireText(data, "phone", 1, 32);
        int priority = optionalInt(data, "priority", 0);
        entity.applyFields(name, phone, priority);
    }
}
