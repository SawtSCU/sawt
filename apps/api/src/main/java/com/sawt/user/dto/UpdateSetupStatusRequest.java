package com.sawt.user.dto;

import jakarta.validation.constraints.NotNull;

public record UpdateSetupStatusRequest(
        @NotNull(message = "step is required.")
        SetupStep step
) {}
