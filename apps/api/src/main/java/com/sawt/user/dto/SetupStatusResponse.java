package com.sawt.user.dto;

import java.time.Instant;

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
