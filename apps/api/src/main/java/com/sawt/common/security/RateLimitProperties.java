package com.sawt.common.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for HTTP rate limiting under the {@code sawt.rate-limit} prefix.
 *
 * @param enabled whether the rate limiting filter is active; defaults to false in development/test
 * @param authCapacity maximum token bucket burst capacity for sensitive auth endpoints; defaults to 10 tokens
 * @param authRefillSeconds duration in seconds to completely refill the auth token bucket; defaults to 60 seconds
 */
@ConfigurationProperties(prefix = "sawt.rate-limit")
public record RateLimitProperties(
        boolean enabled,
        int authCapacity,
        int authRefillSeconds
) {
    public RateLimitProperties {
        if (authCapacity <= 0) {
            authCapacity = 10;
        }
        if (authRefillSeconds <= 0) {
            authRefillSeconds = 60;
        }
    }
}
