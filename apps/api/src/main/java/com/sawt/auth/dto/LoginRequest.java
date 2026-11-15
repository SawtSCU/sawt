package com.sawt.auth.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record LoginRequest(
        @NotBlank(message = "Email is required.")
        @Email(message = "Email is not valid.")
        String email,

        @NotBlank(message = "Password is required.")
        String password,

        @NotNull(message = "Device information is required.")
        @Valid
        DeviceDto device
) {}
