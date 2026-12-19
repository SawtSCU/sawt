package com.sawt.gateway.filter;

import com.sawt.gateway.config.GatewayProperties;
import com.sawt.gateway.error.GatewayErrorWriter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RevokedUserAndIdentityFilterTest {

    private ReactiveStringRedisTemplate redisTemplate;
    private RevokedUserAndIdentityFilter filter;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(ReactiveStringRedisTemplate.class);
        GatewayProperties properties = new GatewayProperties(
                "internal-secret",
                false,
                "sawt-api",
                "sawt-clients",
                "http://api:8080/.well-known/jwks.json",
                true,
                262_144L
        );
        filter = new RevokedUserAndIdentityFilter(redisTemplate, properties, new GatewayErrorWriter(new ObjectMapper()));
    }

    @Test
    void injectsIdentityHeadersForActiveUser() {
        String userId = "11111111-1111-1111-1111-111111111111";
        when(redisTemplate.hasKey("revoked:user:" + userId)).thenReturn(Mono.just(false));

        Jwt jwt = jwtFor(userId);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/me").build());
        ServerWebExchange withPrincipal = exchange.mutate()
                .principal(Mono.just(new JwtAuthenticationToken(jwt)))
                .build();

        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        StepVerifier.create(filter.filter(withPrincipal, ex -> {
            forwarded.set(ex);
            return Mono.empty();
        })).verifyComplete();

        assertNotNull(forwarded.get());
        assertEquals(userId, forwarded.get().getRequest().getHeaders().getFirst(GatewayHeaders.USER_ID));
        assertEquals("internal-secret", forwarded.get().getRequest().getHeaders().getFirst(GatewayHeaders.GATEWAY_AUTH));
    }

    @Test
    void rejectsRevokedUserWithUnauthorized() {
        String userId = "22222222-2222-2222-2222-222222222222";
        when(redisTemplate.hasKey("revoked:user:" + userId)).thenReturn(Mono.just(true));

        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/me").build());
        ServerWebExchange withPrincipal = exchange.mutate()
                .principal(Mono.just(new JwtAuthenticationToken(jwtFor(userId))))
                .build();

        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        StepVerifier.create(filter.filter(withPrincipal, ex -> {
            forwarded.set(ex);
            return Mono.empty();
        })).verifyComplete();

        assertNull(forwarded.get());
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    void failsClosedWhenRedisErrors() {
        String userId = "33333333-3333-3333-3333-333333333333";
        when(redisTemplate.hasKey("revoked:user:" + userId)).thenReturn(Mono.error(new RuntimeException("redis down")));

        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/me").build());
        ServerWebExchange withPrincipal = exchange.mutate()
                .principal(Mono.just(new JwtAuthenticationToken(jwtFor(userId))))
                .build();

        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        StepVerifier.create(filter.filter(withPrincipal, ex -> {
            forwarded.set(ex);
            return Mono.empty();
        })).verifyComplete();

        assertNull(forwarded.get());
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    private static Jwt jwtFor(String userId) {
        return Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .subject(userId)
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(900))
                .build();
    }
}
