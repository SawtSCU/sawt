package com.sawt.user.dto;

import java.util.UUID;

public record UserSummaryDto(
        UUID id,
        String firstName,
        String lastName,
        String email,
        String pictureUrl,
        SetupStep setupStatus
) {}
