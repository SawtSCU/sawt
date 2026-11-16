package com.sawt.common.notification;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Configuration properties for the notification pipeline and transactional outbox relay
 * under the {@code sawt.notification} prefix.
 *
 * @param brokerEnabled whether the RabbitMQ publisher bean is enabled; defaults to true
 * @param consumerEnabled whether the notification consumer listener is enabled; defaults to true
 * @param relayEnabled whether the periodic background outbox draining worker is active; defaults to false
 * @param relayInterval interval between polling iterations of the outbox relay; defaults to 5 seconds
 * @param batchSize maximum number of pending outbox entries to fetch and lock per iteration; defaults to 20
 * @param maxAttempts maximum delivery attempts before marking an outbox entry DEAD; defaults to 6
 */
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
