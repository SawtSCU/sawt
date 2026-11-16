package com.sawt.common.audit;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Component
@EnableConfigurationProperties(AuditProperties.class)
class RequestContextProvider {

    record RequestMetadata(String ipAddress, String userAgent) {
        static final RequestMetadata EMPTY = new RequestMetadata(null, null);
    }

    private final AuditProperties auditProperties;

    RequestContextProvider(AuditProperties auditProperties) {
        this.auditProperties = auditProperties;
    }

    RequestMetadata current() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
            return RequestMetadata.EMPTY;
        }
        HttpServletRequest request = attrs.getRequest();
        return new RequestMetadata(extractClientIp(request), extractUserAgent(request));
    }

    private String extractClientIp(HttpServletRequest request) {
        if (auditProperties.trustForwardedFor()) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                return forwarded.split(",")[0].trim();
            }
        }
        return request.getRemoteAddr();
    }

    private static String extractUserAgent(HttpServletRequest request) {
        String ua = request.getHeader("User-Agent");
        if (ua != null && ua.length() > 512) {
            return ua.substring(0, 512);
        }
        return ua;
    }
}
