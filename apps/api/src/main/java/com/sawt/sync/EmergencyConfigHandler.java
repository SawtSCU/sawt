package com.sawt.sync;

import com.sawt.common.exception.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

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
    protected EmergencyConfig newLive(UUID id, UUID userId, JsonNode data, Instant clampedTs, UUID deviceId, Instant serverNow) {
        String messageText = optionalText(data, "messageText", "", 500);
        boolean smsEnabled = optionalBoolean(data, "smsEnabled", true);
        boolean gpsEnabled = optionalBoolean(data, "gpsEnabled", true);
        short countdownSeconds = parseCountdown(data);
        boolean gestureEnabled = optionalBoolean(data, "gestureEnabled", true);
        return new EmergencyConfig(
                userId, messageText, smsEnabled, gpsEnabled, countdownSeconds, gestureEnabled, clampedTs, deviceId, serverNow);
    }

    @Override
    protected void updateLive(EmergencyConfig existing, JsonNode data, Instant clampedTs, UUID deviceId, Instant serverNow) {
        String messageText = optionalText(data, "messageText", "", 500);
        boolean smsEnabled = optionalBoolean(data, "smsEnabled", true);
        boolean gpsEnabled = optionalBoolean(data, "gpsEnabled", true);
        short countdownSeconds = parseCountdown(data);
        boolean gestureEnabled = optionalBoolean(data, "gestureEnabled", true);
        existing.updateLive(
                messageText, smsEnabled, gpsEnabled, countdownSeconds, gestureEnabled, clampedTs, deviceId, serverNow);
    }

    @Override
    protected EmergencyConfig newTombstone(UUID id, UUID userId, Instant clampedTs, UUID deviceId, Instant serverNow) {
        EmergencyConfig config = new EmergencyConfig(
                userId, "", true, true, (short) 10, true, clampedTs, deviceId, serverNow);
        config.markTombstone(clampedTs, deviceId, serverNow);
        return config;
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
