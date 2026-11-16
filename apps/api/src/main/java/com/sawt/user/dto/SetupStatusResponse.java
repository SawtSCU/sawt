package com.sawt.user.dto;

import java.time.Instant;

/**
 * API response envelope conveying the user's active onboarding step and completion timestamps.
 */
public record SetupStatusResponse(
        SetupStatusData data
) {
    public record SetupStatusData(
            SetupStep currentStep,
            Instant connectionCompletedAt,
            Instant calibrationCompletedAt,
            Instant emergencySetupCompletedAt,
            Instant phoneCompatibilityCompletedAt
    ) {}
}
