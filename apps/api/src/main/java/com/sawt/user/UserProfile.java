package com.sawt.user;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.springframework.data.annotation.LastModifiedDate;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "user_profiles")
class UserProfile {

    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "first_name", nullable = false, length = 50)
    private String firstName;

    @Column(name = "last_name", nullable = false, length = 50)
    private String lastName;

    @Column(name = "picture_url", nullable = false, length = 512)
    private String pictureUrl;

    @Column(name = "arabic_audio_language", length = 16)
    private String arabicAudioLanguage;

    @Column(name = "sign_language_dialect", length = 32)
    private String signLanguageDialect;

    @Column(name = "interface_language", length = 8)
    private String interfaceLanguage;

    @Column(name = "updated_at", nullable = false)
    @LastModifiedDate
    private Instant updatedAt;

    protected UserProfile() {}

    UserProfile(UUID userId, String firstName, String lastName, String pictureUrl) {
        this.userId = userId;
        this.firstName = firstName;
        this.lastName = lastName;
        this.pictureUrl = pictureUrl;
        this.updatedAt = Instant.now();
    }

    UUID getUserId() { return userId; }
    String getFirstName() { return firstName; }
    String getLastName() { return lastName; }
    String getPictureUrl() { return pictureUrl; }
}
