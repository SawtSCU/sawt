package com.sawt.common.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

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
