package com.sawt.common.audit;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "sawt.audit")
record AuditProperties(
        int retentionDays,
        boolean trustForwardedFor
) {
    AuditProperties {
        if (retentionDays <= 0) {
            retentionDays = 90;
        }
    }
}
