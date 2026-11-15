package com.sawt.auth.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sawt.user.dto.UserSummaryDto;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record AuthSuccessResponse(
        AuthData data,
        String message
) {
    public record AuthData(
            String accessToken,
            long accessTokenExpiresIn,
            String refreshToken,
            long refreshTokenExpiresIn,
            UserSummaryDto user
    ) {}
}
