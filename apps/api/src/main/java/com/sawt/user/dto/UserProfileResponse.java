package com.sawt.user.dto;

import java.util.UUID;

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
