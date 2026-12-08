package com.sawt.auth.dto;

import com.sawt.user.dto.UserSummaryDto;

public record AuthSuccessResponse(
        AuthData data
) {
    public record AuthData(
            String accessToken,
            long accessTokenExpiresIn,
            String refreshToken,
            long refreshTokenExpiresIn,
            UserSummaryDto user
    ) {}
}
