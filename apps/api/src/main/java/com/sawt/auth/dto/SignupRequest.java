package com.sawt.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SignupRequest(
        @NotBlank(message = "First name is required.")
        @Size(min = 1, max = 50, message = "First name must be between 1 and 50 characters.")
        String firstName,

        @NotBlank(message = "Last name is required.")
        @Size(min = 1, max = 50, message = "Last name must be between 1 and 50 characters.")
        String lastName,

        @NotBlank(message = "Email is required.")
        @Email(message = "Email is not valid.")
        @Size(max = 254, message = "Email must not exceed 254 characters.")
        String email,

        @NotBlank(message = "Password is required.")
        @Size(min = 10, max = 128, message = "Password must be between 10 and 128 characters.")
        String password,

        @NotBlank(message = "Password confirmation is required.")
        @Size(min = 10, max = 128, message = "Password confirmation must be between 10 and 128 characters.")
        String passwordConfirm
) {}
