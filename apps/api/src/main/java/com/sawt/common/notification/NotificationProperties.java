package com.sawt.common.notification;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "sawt.notification")
record NotificationProperties(
        boolean brokerEnabled,
        boolean consumerEnabled,
        boolean relayEnabled,
        Duration relayInterval,
        int batchSize,
        int maxAttempts
) {
    NotificationProperties {
        if (relayInterval == null || relayInterval.isNegative() || relayInterval.isZero()) {
            relayInterval = Duration.ofSeconds(5);
        }
        if (batchSize <= 0) {
            batchSize = 20;
        }
        if (maxAttempts <= 0) {
            maxAttempts = 6;
        }
    }
}
