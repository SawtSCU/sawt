package com.sawt.account;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Configuration properties for the staged account erasure pipeline under {@code sawt.account.erasure}.
 */
@ConfigurationProperties(prefix = "sawt.account.erasure")
public record ErasureProperties(
        Duration gracePeriod,
        boolean purgeEnabled,
        Duration purgeInterval,
        int batchSize,
        Duration staleInProgressThreshold
) {
    public ErasureProperties {
        if (gracePeriod == null || gracePeriod.isNegative() || gracePeriod.isZero()) {
            gracePeriod = Duration.ofDays(30);
        }
        if (purgeInterval == null || purgeInterval.isNegative() || purgeInterval.isZero()) {
            purgeInterval = Duration.ofMinutes(15);
        }
        if (batchSize <= 0) {
            batchSize = 50;
        }
        if (staleInProgressThreshold == null || staleInProgressThreshold.isNegative() || staleInProgressThreshold.isZero()) {
            staleInProgressThreshold = Duration.ofMinutes(10);
        }
    }
}
