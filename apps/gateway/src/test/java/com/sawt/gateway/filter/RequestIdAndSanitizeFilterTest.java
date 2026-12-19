package com.sawt.gateway.filter;

import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class RequestIdAndSanitizeFilterTest {

    private final RequestIdAndSanitizeFilter filter = new RequestIdAndSanitizeFilter();

    @Test
    void stripsSpoofedHeadersAndAssignsRequestId() {
        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/me")
                .header(GatewayHeaders.USER_ID, "evil-user")
                .header(GatewayHeaders.GATEWAY_AUTH, "fake-secret")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        StepVerifier.create(filter.filter(exchange, ex -> {
            forwarded.set(ex);
            return Mono.empty();
        })).verifyComplete();

        assertNull(forwarded.get().getRequest().getHeaders().getFirst(GatewayHeaders.USER_ID));
        assertNull(forwarded.get().getRequest().getHeaders().getFirst(GatewayHeaders.GATEWAY_AUTH));

        String requestId = forwarded.get().getRequest().getHeaders().getFirst(GatewayHeaders.REQUEST_ID);
        assertNotNull(requestId);
        assertEquals(requestId, exchange.getResponse().getHeaders().getFirst(GatewayHeaders.REQUEST_ID));
        assertEquals(requestId, forwarded.get().getAttribute(GatewayHeaders.REQUEST_ID_ATTR));
    }

    @Test
    void sanitizesControlCharactersFromClientRequestId() {
        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/me")
                .header(GatewayHeaders.REQUEST_ID, "req\r\n-123\t45")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        StepVerifier.create(filter.filter(exchange, ex -> {
            forwarded.set(ex);
            return Mono.empty();
        })).verifyComplete();

        assertEquals("req-12345", forwarded.get().getRequest().getHeaders().getFirst(GatewayHeaders.REQUEST_ID));
    }
}
