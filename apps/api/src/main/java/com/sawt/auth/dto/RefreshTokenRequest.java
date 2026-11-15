package com.sawt.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record RefreshTokenRequest(
        @NotBlank(message = "refreshToken is required.")
        String refreshToken,

        @NotNull(message = "deviceId is required.")
        UUID deviceId
) {}
