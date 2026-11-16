package com.sawt.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ResetPasswordRequest(
        @NotBlank(message = "token is required.")
        String token,

        @NotBlank(message = "password is required.")
        @Size(min = 10, max = 128, message = "Password must be between 10 and 128 characters.")
        String password,

        @NotBlank(message = "passwordConfirm is required.")
        @Size(min = 10, max = 128, message = "Password confirmation must be between 10 and 128 characters.")
        String passwordConfirm
) {}
