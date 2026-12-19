package com.sawt.common.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration properties for HTTP rate limiting under the {@code sawt.rate-limit} prefix.
 *
 * @param enabled whether rate limiting filters are active; defaults to false in development/test
 * @param authCapacity burst capacity for IP-based auth endpoints; defaults to 10 tokens
 * @param authRefillSeconds refill duration in seconds for auth endpoints; defaults to 60 seconds
 * @param syncUploadCapacity per-user burst capacity for {@code POST /api/v1/sync/upload}; defaults to 60
 * @param syncUploadRefillSeconds refill duration in seconds for sync upload; defaults to 60 seconds
 * @param accountDeleteCapacity per-user burst capacity for {@code DELETE /api/v1/users/me}; defaults to 3
 * @param accountDeleteRefillSeconds refill duration in seconds for account delete; defaults to 3600 seconds
 */
@ConfigurationProperties(prefix = "sawt.rate-limit")
public record RateLimitProperties(
        boolean enabled,
        int authCapacity,
        int authRefillSeconds,
        int syncUploadCapacity,
        int syncUploadRefillSeconds,
        int accountDeleteCapacity,
        int accountDeleteRefillSeconds
) {
    @ConstructorBinding
    public RateLimitProperties {
        if (authCapacity <= 0) {
            authCapacity = 10;
        }
        if (authRefillSeconds <= 0) {
            authRefillSeconds = 60;
        }
        if (syncUploadCapacity <= 0) {
            syncUploadCapacity = 60;
        }
        if (syncUploadRefillSeconds <= 0) {
            syncUploadRefillSeconds = 60;
        }
        if (accountDeleteCapacity <= 0) {
            accountDeleteCapacity = 3;
        }
        if (accountDeleteRefillSeconds <= 0) {
            accountDeleteRefillSeconds = 3600;
        }
    }

    public RateLimitProperties(boolean enabled, int authCapacity, int authRefillSeconds) {
        this(enabled, authCapacity, authRefillSeconds, 60, 60, 3, 3600);
    }
}
