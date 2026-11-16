package com.sawt.common.mail;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "sawt.mail")
record MailProperties(String from) {
    MailProperties {
        if (from == null || from.isBlank()) {
            from = "noreply@sawt.app";
        }
    }
}
