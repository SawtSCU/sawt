package com.sawt.sync.usersettings;

import com.sawt.common.exception.ApiException;
import com.sawt.sync.AbstractSyncEntityHandler;
import com.sawt.sync.LwwResolver;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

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
    protected UserSettings newEmpty() {
        return new UserSettings();
    }

    @Override
    protected void applyData(UserSettings entity, JsonNode data) {
        boolean historyRecording = optionalBoolean(data, "historyRecordingEnabled", false);
        String storageMode = parseStorageMode(data);
        boolean hapticsEnabled = optionalBoolean(data, "hapticsEnabled", true);
        Map<String, Object> preferences = parsePreferences(data);
        entity.applyFields(historyRecording, storageMode, hapticsEnabled, preferences);
    }

    @Override
    protected void applyTombstoneDefaults(UserSettings entity) {
        entity.applyFields(false, "TRANSLATED_ONLY", true, Map.of());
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
