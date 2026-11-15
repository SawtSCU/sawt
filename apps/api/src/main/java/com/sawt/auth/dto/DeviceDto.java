package com.sawt.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.util.UUID;

public record DeviceDto(
        @NotNull(message = "deviceId is required.")
        UUID deviceId,

        @NotBlank(message = "platform is required.")
        @Pattern(regexp = "android|ios", message = "platform must be android or ios.")
        String platform,

        String name,
        String pushToken
) {}
