package com.sawt.user;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.Instant;
import java.util.UUID;

/**
 * 1:1 personal profile and localization preferences entity mapped to {@code user_profiles}.
 * Stores display name, avatar URL, and separate language preferences for Arabic audio output,
 * sign-language dialect, and UI language.
 */
@Entity
@Table(name = "user_profiles")
@EntityListeners(AuditingEntityListener.class)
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

    void updateNames(String firstName, String lastName) {
        if (firstName != null && !firstName.isBlank()) {
            this.firstName = firstName.trim();
        }
        if (lastName != null && !lastName.isBlank()) {
            this.lastName = lastName.trim();
        }
    }

    void updateOnboardingLanguages(String arabicAudioLanguage, String signLanguageDialect, String interfaceLanguage) {
        if (arabicAudioLanguage != null && !arabicAudioLanguage.isBlank()) {
            this.arabicAudioLanguage = arabicAudioLanguage.trim();
        }
        if (signLanguageDialect != null && !signLanguageDialect.isBlank()) {
            this.signLanguageDialect = signLanguageDialect.trim();
        }
        if (interfaceLanguage != null && !interfaceLanguage.isBlank()) {
            this.interfaceLanguage = interfaceLanguage.trim();
        }
    }

    String getArabicAudioLanguage() { return arabicAudioLanguage; }
    String getSignLanguageDialect() { return signLanguageDialect; }
    String getInterfaceLanguage() { return interfaceLanguage; }

    UUID getUserId() { return userId; }
    String getFirstName() { return firstName; }
    String getLastName() { return lastName; }
    String getPictureUrl() { return pictureUrl; }
}
