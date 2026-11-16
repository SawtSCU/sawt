package com.sawt.auth.dto;

public record RefreshTokenResponse(
        RefreshData data
) {
    public record RefreshData(
            String accessToken,
            long accessTokenExpiresIn,
            String refreshToken,
            long refreshTokenExpiresIn
    ) {}
}
