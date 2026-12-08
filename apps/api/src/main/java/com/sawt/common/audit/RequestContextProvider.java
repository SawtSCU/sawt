package com.sawt.common.audit;

import com.sawt.common.security.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Component
@EnableConfigurationProperties(AuditProperties.class)
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class RequestContextProvider {

    record RequestMetadata(String ipAddress, String userAgent) {
        static final RequestMetadata EMPTY = new RequestMetadata(null, null);
    }

    private final ClientIpResolver clientIpResolver;

    RequestMetadata current() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
            return RequestMetadata.EMPTY;
        }
        HttpServletRequest request = attrs.getRequest();
        return new RequestMetadata(clientIpResolver.resolve(request), extractUserAgent(request));
    }

    private static String extractUserAgent(HttpServletRequest request) {
        String ua = request.getHeader("User-Agent");
        if (ua != null && ua.length() > 512) {
            return ua.substring(0, 512);
        }
        return ua;
    }
}
