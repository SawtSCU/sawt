package com.sawt.sync;

import com.sawt.common.exception.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
class UserSettingsHandler extends AbstractSyncEntityHandler<UserSettings> {

    private static final Set<String> STORAGE_MODES = Set.of("TRANSLATED_ONLY", "FULL_DIALOGUE");
    private static final int MAX_PREFERENCES_BYTES = 4096;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final ObjectMapper objectMapper;

    UserSettingsHandler(UserSettingsRepository repository, LwwResolver lwwResolver, ObjectMapper objectMapper) {
        super(repository, lwwResolver);
        this.objectMapper = objectMapper;
    }

    @Override
    public String entityName() {
        return "user_settings";
    }

    @Override
    protected boolean isSingleton() {
        return true;
    }

    @Override
    protected UserSettings newLive(UUID id, UUID userId, JsonNode data, Instant clampedTs, UUID deviceId, Instant serverNow) {
        boolean historyRecording = optionalBoolean(data, "historyRecordingEnabled", false);
        String storageMode = parseStorageMode(data);
        boolean hapticsEnabled = optionalBoolean(data, "hapticsEnabled", true);
        Map<String, Object> preferences = parsePreferences(data);
        return new UserSettings(userId, historyRecording, storageMode, hapticsEnabled, preferences, clampedTs, deviceId, serverNow);
    }

    @Override
    protected void updateLive(UserSettings existing, JsonNode data, Instant clampedTs, UUID deviceId, Instant serverNow) {
        boolean historyRecording = optionalBoolean(data, "historyRecordingEnabled", false);
        String storageMode = parseStorageMode(data);
        boolean hapticsEnabled = optionalBoolean(data, "hapticsEnabled", true);
        Map<String, Object> preferences = parsePreferences(data);
        existing.updateLive(historyRecording, storageMode, hapticsEnabled, preferences, clampedTs, deviceId, serverNow);
    }

    @Override
    protected UserSettings newTombstone(UUID id, UUID userId, Instant clampedTs, UUID deviceId, Instant serverNow) {
        UserSettings settings = new UserSettings(
                userId, false, "TRANSLATED_ONLY", true, Map.of(), clampedTs, deviceId, serverNow);
        settings.markTombstone(clampedTs, deviceId, serverNow);
        return settings;
    }

    private static String parseStorageMode(JsonNode data) {
        String mode = optionalText(data, "storageMode", "TRANSLATED_ONLY", 32);
        if (!STORAGE_MODES.contains(mode)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED",
                    "storageMode must be TRANSLATED_ONLY or FULL_DIALOGUE."
            );
        }
        return mode;
    }

    private Map<String, Object> parsePreferences(JsonNode data) {
        JsonNode prefsNode = data.get("preferences");
        if (prefsNode == null || prefsNode.isNull()) {
            return Map.of();
        }
        if (!prefsNode.isObject()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "preferences must be a JSON object.");
        }
        String json = objectMapper.writeValueAsString(prefsNode);
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_PREFERENCES_BYTES) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED",
                    "preferences must not exceed 4096 bytes."
            );
        }
        return objectMapper.convertValue(prefsNode, MAP_TYPE);
    }
}
