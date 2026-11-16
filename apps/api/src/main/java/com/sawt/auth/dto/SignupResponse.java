package com.sawt.auth.dto;

public record SignupResponse(
        SignupData data,
        String message
) {
    public record SignupData(
            String email,
            boolean emailVerified
    ) {}
}
