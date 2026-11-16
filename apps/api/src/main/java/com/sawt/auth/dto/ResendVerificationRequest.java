package com.sawt.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

public record ResendVerificationRequest(
        @NotBlank(message = "email is required.")
        @Email(message = "Email is not valid.")
        String email
) {}
