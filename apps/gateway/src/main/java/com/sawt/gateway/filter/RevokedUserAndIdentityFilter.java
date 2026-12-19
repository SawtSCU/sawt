package com.sawt.gateway.filter;

import com.sawt.gateway.config.GatewayProperties;
import com.sawt.gateway.error.GatewayErrorWriter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Optional;

/**
 * Post-authentication global filter that:
 * <ul>
 *   <li>Checks Redis {@code revoked:user:<subId>} to immediately reject unexpired JWTs for deleted or
 *       {@code PENDING_DELETION} users (failing closed if Redis is unreachable).</li>
 *   <li>Injects {@code X-User-Id} and {@code X-Gateway-Auth} for authenticated upstream calls.</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RevokedUserAndIdentityFilter implements GlobalFilter, Ordered {

    public static final String REVOKED_KEY_PREFIX = "revoked:user:";

    private final ReactiveStringRedisTemplate redisTemplate;
    private final GatewayProperties properties;
    private final GatewayErrorWriter errorWriter;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return exchange.getPrincipal()
                .filter(JwtAuthenticationToken.class::isInstance)
                .cast(JwtAuthenticationToken.class)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(opt -> opt
                        .map(jwtAuth -> handleAuthenticated(exchange, chain, jwtAuth))
                        .orElseGet(() -> chain.filter(exchange)));
    }

    private Mono<Void> handleAuthenticated(
            ServerWebExchange exchange,
            GatewayFilterChain chain,
            JwtAuthenticationToken jwtAuth
    ) {
        String userId = jwtAuth.getToken().getSubject();
        if (userId == null || userId.isBlank()) {
            return errorWriter.write(exchange, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid token subject.");
        }

        if (!properties.revocationEnabled()) {
            return forwardWithIdentity(exchange, chain, userId);
        }

        String revocationKey = REVOKED_KEY_PREFIX + userId;
        return redisTemplate.hasKey(revocationKey)
                .onErrorResume(ex -> {
                    log.warn("Redis revocation check failed for key={}: failing closed", revocationKey, ex);
                    return Mono.just(true);
                })
                .flatMap(revoked -> {
                    if (Boolean.TRUE.equals(revoked)) {
                        return errorWriter.write(
                                exchange,
                                HttpStatus.UNAUTHORIZED,
                                "UNAUTHORIZED",
                                "Account is no longer active."
                        );
                    }
                    return forwardWithIdentity(exchange, chain, userId);
                });
    }

    private Mono<Void> forwardWithIdentity(ServerWebExchange exchange, GatewayFilterChain chain, String userId) {
        ServerHttpRequest mutated = exchange.getRequest().mutate()
                .headers(headers -> {
                    headers.set(GatewayHeaders.USER_ID, userId);
                    if (!properties.sharedSecret().isBlank()) {
                        headers.set(GatewayHeaders.GATEWAY_AUTH, properties.sharedSecret());
                    }
                })
                .build();
        return chain.filter(exchange.mutate().request(mutated).build());
    }

    @Override
    public int getOrder() {
        return -10;
    }
}
