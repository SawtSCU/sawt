package com.sawt.gateway.config;

import com.sawt.gateway.filter.GatewayHeaders;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;

/**
 * Redis rate-limiter key resolvers for IP-based public auth routes and per-user protected routes.
 */
@Configuration
public class RateLimitConfig {

    @Bean
    @Primary
    public KeyResolver ipKeyResolver(GatewayProperties properties) {
        return exchange -> Mono.just(resolveClientIp(exchange, properties.trustForwardedFor())
                + ":" + exchange.getRequest().getPath().value());
    }

    @Bean
    public KeyResolver userKeyResolver(GatewayProperties properties) {
        return exchange -> exchange.getPrincipal()
                .filter(JwtAuthenticationToken.class::isInstance)
                .cast(JwtAuthenticationToken.class)
                .map(jwt -> "user:" + jwt.getToken().getSubject())
                .switchIfEmpty(Mono.fromSupplier(() ->
                        "ip:" + resolveClientIp(exchange, properties.trustForwardedFor())));
    }

    static String resolveClientIp(ServerWebExchange exchange, boolean trustForwardedFor) {
        if (trustForwardedFor) {
            String forwarded = exchange.getRequest().getHeaders().getFirst(GatewayHeaders.FORWARDED_FOR);
            if (forwarded != null && !forwarded.isBlank()) {
                return forwarded.split(",")[0].trim();
            }
        }
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        if (remote != null && remote.getAddress() != null) {
            return remote.getAddress().getHostAddress();
        }
        return "unknown";
    }
}
