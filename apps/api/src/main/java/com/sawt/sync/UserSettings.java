package com.sawt.sync;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Entity
@Table(name = "user_settings")
class UserSettings extends SyncedEntity {

    @Column(name = "history_recording_enabled", nullable = false)
    private boolean historyRecordingEnabled;

    @Column(name = "storage_mode", nullable = false, length = 32)
    private String storageMode;

    @Column(name = "haptics_enabled", nullable = false)
    private boolean hapticsEnabled;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "preferences", nullable = false, columnDefinition = "jsonb")
    private Map<String, Object> preferences;

    protected UserSettings() {}

    UserSettings(
            UUID userId,
            boolean historyRecordingEnabled,
            String storageMode,
            boolean hapticsEnabled,
            Map<String, Object> preferences,
            Instant clientUpdatedAt,
            UUID deviceId,
            Instant serverNow
    ) {
        initNew(userId, userId, clientUpdatedAt, deviceId, serverNow);
        this.historyRecordingEnabled = historyRecordingEnabled;
        this.storageMode = storageMode;
        this.hapticsEnabled = hapticsEnabled;
        this.preferences = preferences;
    }

    void updateLive(
            boolean historyRecordingEnabled,
            String storageMode,
            boolean hapticsEnabled,
            Map<String, Object> preferences,
            Instant clientUpdatedAt,
            UUID deviceId,
            Instant serverNow
    ) {
        touchLive(clientUpdatedAt, deviceId, serverNow);
        this.historyRecordingEnabled = historyRecordingEnabled;
        this.storageMode = storageMode;
        this.hapticsEnabled = hapticsEnabled;
        this.preferences = preferences;
    }

    boolean isHistoryRecordingEnabled() { return historyRecordingEnabled; }
    String getStorageMode() { return storageMode; }
    boolean isHapticsEnabled() { return hapticsEnabled; }
    Map<String, Object> getPreferences() { return preferences; }
}
