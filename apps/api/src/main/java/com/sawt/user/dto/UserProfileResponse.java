package com.sawt.user.dto;

import java.util.UUID;

/**
 * API response envelope returning comprehensive user profile details and localization preferences.
 */
public record UserProfileResponse(
        ProfileData data
) {
    public record ProfileData(
            UUID id,
            String email,
            String firstName,
            String lastName,
            String pictureUrl,
            String arabicAudioLanguage,
            String signLanguageDialect,
            String interfaceLanguage,
            SetupStep setupStatus
    ) {}
}
