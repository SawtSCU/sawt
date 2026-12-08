package com.sawt.common.notification;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for the notification pipeline and transactional outbox relay
 * under the {@code sawt.notification} prefix.
 *
 * @param relayEnabled whether the periodic background outbox draining worker is active; defaults to false
 * @param batchSize maximum number of pending outbox entries to fetch and lock per iteration; defaults to 20
 * @param maxAttempts maximum delivery attempts before marking an outbox entry DEAD; defaults to 6
 */
@ConfigurationProperties(prefix = "sawt.notification")
record NotificationProperties(
        boolean relayEnabled,
        int batchSize,
        int maxAttempts
) {
    NotificationProperties {
        if (batchSize <= 0) {
            batchSize = 20;
        }
        if (maxAttempts <= 0) {
            maxAttempts = 6;
        }
    }
}
