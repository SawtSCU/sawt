package com.sawt.user.dto;

import java.util.UUID;

public record UserCredentialsView(
        UUID userId,
        String email,
        String passwordHash,
        boolean emailVerified
) {}
