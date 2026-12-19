package com.sawt.gateway.filter;

import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Highest-precedence reactive filter that:
 * <ul>
 *   <li>Strips client-supplied internal trust headers ({@code X-User-Id}, {@code X-Gateway-Auth}).</li>
 *   <li>Sanitizes or assigns {@code X-Request-Id} (removing control characters against log injection).</li>
 *   <li>Echoes {@code X-Request-Id} on every response, including security rejections.</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdAndSanitizeFilter implements WebFilter {

    private static final int MAX_REQUEST_ID_LENGTH = 64;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String rawRequestId = exchange.getRequest().getHeaders().getFirst(GatewayHeaders.REQUEST_ID);
        String requestId = sanitizeOrGenerate(rawRequestId);

        exchange.getAttributes().put(GatewayHeaders.REQUEST_ID_ATTR, requestId);
        exchange.getResponse().getHeaders().set(GatewayHeaders.REQUEST_ID, requestId);

        ServerHttpRequest mutatedRequest = exchange.getRequest().mutate()
                .headers(headers -> {
                    headers.remove(GatewayHeaders.USER_ID);
                    headers.remove(GatewayHeaders.GATEWAY_AUTH);
                    headers.set(GatewayHeaders.REQUEST_ID, requestId);
                })
                .build();

        ServerWebExchange mutatedExchange = exchange.mutate().request(mutatedRequest).build();
        mutatedExchange.getAttributes().put(GatewayHeaders.REQUEST_ID_ATTR, requestId);

        MDC.put("requestId", requestId);
        return chain.filter(mutatedExchange)
                .doFinally(signal -> MDC.remove("requestId"));
    }

    static String sanitizeOrGenerate(String raw) {
        if (raw == null || raw.isBlank()) {
            return generateId();
        }
        String sanitized = raw.replaceAll("[\\r\\n\\t]", "").trim();
        if (sanitized.isEmpty()) {
            return generateId();
        }
        return sanitized.length() > MAX_REQUEST_ID_LENGTH
                ? sanitized.substring(0, MAX_REQUEST_ID_LENGTH)
                : sanitized;
    }

    private static String generateId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
