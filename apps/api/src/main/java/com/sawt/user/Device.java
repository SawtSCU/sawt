package com.sawt.user;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * Registered mobile/client device entity mapped to {@code devices}.
 * Associates a client-generated {@code device_id} with a user account, platform metadata,
 * optional push token, and last-seen activity timestamp for per-device refresh-token binding.
 */
@Entity
@Table(name = "devices")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class Device {

    @Getter(AccessLevel.PACKAGE)
    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "device_id", nullable = false, updatable = false)
    private UUID deviceId;

    @Column(name = "platform", nullable = false, length = 16)
    private String platform;

    @Column(name = "name", length = 120)
    private String name;

    @Column(name = "push_token", length = 512)
    private String pushToken;

    @Column(name = "last_seen_at", nullable = false)
    private Instant lastSeenAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    Device(UUID id, UUID userId, UUID deviceId, String platform, String name, String pushToken) {
        Instant now = Instant.now();
        this.id = id;
        this.userId = userId;
        this.deviceId = deviceId;
        this.platform = platform;
        this.name = name;
        this.pushToken = pushToken;
        this.lastSeenAt = now;
        this.createdAt = now;
    }

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }

    /**
     * Updates device platform metadata, device name, push notification token, and refreshes {@code lastSeenAt}.
     *
     * @param platform client operating system or runtime platform (e.g. {@code ANDROID})
     * @param name human-readable device model or name
     * @param pushToken optional FCM or APNS push token for remote notifications
     */
    void updateActivity(String platform, String name, String pushToken) {
        this.platform = platform;
        this.name = name;
        this.pushToken = pushToken;
        this.lastSeenAt = Instant.now();
    }
}
