package com.sawt.user;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 1:1 personal profile and localization preferences entity mapped to {@code user_profiles}.
 * Stores display name, avatar URL, and separate language preferences for Arabic audio output,
 * sign-language dialect, and UI language.
 */
@Entity
@Table(name = "user_profiles")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class UserProfile {

    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "first_name", nullable = false, length = 50)
    private String firstName;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "last_name", nullable = false, length = 50)
    private String lastName;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "picture_url", nullable = false, length = 512)
    private String pictureUrl;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "arabic_audio_language", length = 16)
    private String arabicAudioLanguage;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "sign_language_dialect", length = 32)
    private String signLanguageDialect;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "interface_language", length = 8)
    private String interfaceLanguage;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    UserProfile(UUID userId, String firstName, String lastName, String pictureUrl) {
        this.userId = userId;
        this.firstName = firstName;
        this.lastName = lastName;
        this.pictureUrl = pictureUrl;
        this.updatedAt = Instant.now();
    }

    @PrePersist
    @PreUpdate
    void onTouch() {
        updatedAt = Instant.now();
    }

    /**
     * Updates user display names, ignoring null or blank inputs and trimming leading/trailing whitespace.
     *
     * @param firstName updated first name (optional)
     * @param lastName updated last name (optional)
     */
    void updateNames(String firstName, String lastName) {
        updateIfPresent(firstName, v -> this.firstName = v);
        updateIfPresent(lastName, v -> this.lastName = v);
    }

    /**
     * Updates localization preferences configured during onboarding, ignoring null or blank inputs.
     *
     * @param arabicAudioLanguage speech synthesis dialect (e.g. {@code ar-EG})
     * @param signLanguageDialect sign-language dialect model identifier
     * @param interfaceLanguage application UI language code (e.g. {@code ar} or {@code en})
     */
    void updateOnboardingLanguages(String arabicAudioLanguage, String signLanguageDialect, String interfaceLanguage) {
        updateIfPresent(arabicAudioLanguage, v -> this.arabicAudioLanguage = v);
        updateIfPresent(signLanguageDialect, v -> this.signLanguageDialect = v);
        updateIfPresent(interfaceLanguage, v -> this.interfaceLanguage = v);
    }

    private static void updateIfPresent(String value, Consumer<String> setter) {
        if (value != null && !value.isBlank()) {
            setter.accept(value.trim());
        }
    }
}
