package com.sawt.user.dto;

import jakarta.validation.constraints.NotNull;

/**
 * Request payload for recording the completion of an onboarding setup step.
 */
public record UpdateSetupStatusRequest(
        @NotNull(message = "step is required.")
        SetupStep step
) {}
