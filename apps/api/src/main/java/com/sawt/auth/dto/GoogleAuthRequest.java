package com.sawt.auth.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * Request payload for mobile-native Google Sign-In using a Google OIDC ID token.
 */
public record GoogleAuthRequest(
        @NotBlank(message = "idToken is required.")
        String idToken,

        @NotNull(message = "Device information is required.")
        @Valid
        DeviceDto device
) {}
