package com.sawt.sync.emergencyconfig;

import com.sawt.sync.SyncedEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "emergency_config")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class EmergencyConfig extends SyncedEntity {

    @Column(name = "message_text", nullable = false, length = 500)
    private String messageText;

    @Column(name = "sms_enabled", nullable = false)
    private boolean smsEnabled;

    @Column(name = "gps_enabled", nullable = false)
    private boolean gpsEnabled;

    @Column(name = "countdown_seconds", nullable = false)
    private short countdownSeconds;

    @Column(name = "gesture_enabled", nullable = false)
    private boolean gestureEnabled;

    void applyFields(
            String messageText,
            boolean smsEnabled,
            boolean gpsEnabled,
            short countdownSeconds,
            boolean gestureEnabled
    ) {
        this.messageText = messageText;
        this.smsEnabled = smsEnabled;
        this.gpsEnabled = gpsEnabled;
        this.countdownSeconds = countdownSeconds;
        this.gestureEnabled = gestureEnabled;
    }
}
