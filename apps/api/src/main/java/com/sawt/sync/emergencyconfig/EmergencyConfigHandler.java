package com.sawt.sync.emergencyconfig;

import com.sawt.common.exception.ApiException;
import com.sawt.sync.AbstractSyncEntityHandler;
import com.sawt.sync.LwwResolver;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
class EmergencyConfigHandler extends AbstractSyncEntityHandler<EmergencyConfig> {

    EmergencyConfigHandler(EmergencyConfigRepository repository, LwwResolver lwwResolver) {
        super(repository, lwwResolver);
    }

    @Override
    public String entityName() {
        return "emergency_config";
    }

    @Override
    protected boolean isSingleton() {
        return true;
    }

    @Override
    protected EmergencyConfig newEmpty() {
        return new EmergencyConfig();
    }

    @Override
    protected void applyData(EmergencyConfig entity, JsonNode data) {
        String messageText = optionalText(data, "messageText", "", 500);
        boolean smsEnabled = optionalBoolean(data, "smsEnabled", true);
        boolean gpsEnabled = optionalBoolean(data, "gpsEnabled", true);
        short countdownSeconds = parseCountdown(data);
        boolean gestureEnabled = optionalBoolean(data, "gestureEnabled", true);
        entity.applyFields(messageText, smsEnabled, gpsEnabled, countdownSeconds, gestureEnabled);
    }

    @Override
    protected void applyTombstoneDefaults(EmergencyConfig entity) {
        entity.applyFields("", true, true, (short) 10, true);
    }

    private static short parseCountdown(JsonNode data) {
        int val = optionalInt(data, "countdownSeconds", 10);
        if (val < 3 || val > 30) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED",
                    "countdownSeconds must be between 3 and 30."
            );
        }
        return (short) val;
    }
}
