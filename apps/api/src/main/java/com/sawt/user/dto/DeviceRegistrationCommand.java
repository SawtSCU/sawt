package com.sawt.user.dto;

import java.util.UUID;

/**
 * Cross-slice command payload carrying client device registration and telemetry details.
 *
 * @param deviceId client-side hardware/installation UUID
 * @param platform client operating system platform (e.g. {@code ANDROID})
 * @param name human-readable device model or name
 * @param pushToken optional push notification device token
 */
public record DeviceRegistrationCommand(
        UUID deviceId,
        String platform,
        String name,
        String pushToken
) {}
