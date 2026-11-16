package com.sawt.user.dto;

import jakarta.validation.constraints.Size;

/**
 * Request payload for updating basic profile information (first name and last name).
 */
public record UpdateProfileRequest(
        @Size(min = 1, max = 50, message = "First name must be between 1 and 50 characters.")
        String firstName,

        @Size(min = 1, max = 50, message = "Last name must be between 1 and 50 characters.")
        String lastName
) {}
