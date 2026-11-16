package com.sawt.auth.dto;

import jakarta.validation.constraints.NotBlank;

public record LogoutRequest(
        @NotBlank(message = "refreshToken is required.")
        String refreshToken,

        Boolean allDevices
) {
    public boolean isAllDevices() {
        return Boolean.TRUE.equals(allDevices);
    }
}
