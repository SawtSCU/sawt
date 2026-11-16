package com.sawt.user.dto;

import jakarta.validation.constraints.Size;

/**
 * Request payload for configuring language and dialect preferences during onboarding.
 */
public record UpdateOnboardingProfileRequest(
        @Size(max = 16, message = "arabicAudioLanguage must not exceed 16 characters.")
        String arabicAudioLanguage,

        @Size(max = 32, message = "signLanguageDialect must not exceed 32 characters.")
        String signLanguageDialect,

        @Size(max = 8, message = "interfaceLanguage must not exceed 8 characters.")
        String interfaceLanguage
) {}
