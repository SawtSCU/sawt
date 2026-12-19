package com.sawt.sync.usersettings;

import com.sawt.sync.SyncedEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.util.Map;

@Entity
@Table(name = "user_settings")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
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

    void applyFields(
            boolean historyRecordingEnabled,
            String storageMode,
            boolean hapticsEnabled,
            Map<String, Object> preferences
    ) {
        this.historyRecordingEnabled = historyRecordingEnabled;
        this.storageMode = storageMode;
        this.hapticsEnabled = hapticsEnabled;
        this.preferences = preferences;
    }
}
