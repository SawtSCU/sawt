package com.sawt.sync;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "emergency_config")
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

    protected EmergencyConfig() {}

    EmergencyConfig(
            UUID userId,
            String messageText,
            boolean smsEnabled,
            boolean gpsEnabled,
            short countdownSeconds,
            boolean gestureEnabled,
            Instant clientUpdatedAt,
            UUID deviceId,
            Instant serverNow
    ) {
        initNew(userId, userId, clientUpdatedAt, deviceId, serverNow);
        this.messageText = messageText;
        this.smsEnabled = smsEnabled;
        this.gpsEnabled = gpsEnabled;
        this.countdownSeconds = countdownSeconds;
        this.gestureEnabled = gestureEnabled;
    }

    void updateLive(
            String messageText,
            boolean smsEnabled,
            boolean gpsEnabled,
            short countdownSeconds,
            boolean gestureEnabled,
            Instant clientUpdatedAt,
            UUID deviceId,
            Instant serverNow
    ) {
        touchLive(clientUpdatedAt, deviceId, serverNow);
        this.messageText = messageText;
        this.smsEnabled = smsEnabled;
        this.gpsEnabled = gpsEnabled;
        this.countdownSeconds = countdownSeconds;
        this.gestureEnabled = gestureEnabled;
    }

    String getMessageText() { return messageText; }
    boolean isSmsEnabled() { return smsEnabled; }
    boolean isGpsEnabled() { return gpsEnabled; }
    short getCountdownSeconds() { return countdownSeconds; }
    boolean isGestureEnabled() { return gestureEnabled; }
}
