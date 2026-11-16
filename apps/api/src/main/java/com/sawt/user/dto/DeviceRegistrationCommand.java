package com.sawt.user.dto;

import java.util.UUID;

public record DeviceRegistrationCommand(
        UUID deviceId,
        String platform,
        String name,
        String pushToken
) {}
