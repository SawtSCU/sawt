package com.sawt.common.mail;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for outbound mail delivery under the {@code sawt.mail} prefix.
 *
 * @param from default sender address used in outbound email headers; defaults to {@code noreply@sawt.app}
 */
@ConfigurationProperties(prefix = "sawt.mail")
record MailProperties(String from) {
    MailProperties {
        if (from == null || from.isBlank()) {
            from = "noreply@sawt.app";
        }
    }
}
