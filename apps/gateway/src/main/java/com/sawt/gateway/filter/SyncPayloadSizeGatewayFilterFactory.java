package com.sawt.gateway.filter;

import com.sawt.gateway.config.GatewayProperties;
import com.sawt.gateway.error.GatewayErrorWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Route-level filter enforcing the maximum body size (default 256 KB) on {@code POST /api/v1/sync/upload}.
 * Handles both {@code Content-Length} and chunked transfer encoding, returning {@code 413 SYNC_BATCH_TOO_LARGE}.
 */
@Component
public class SyncPayloadSizeGatewayFilterFactory
        extends AbstractGatewayFilterFactory<SyncPayloadSizeGatewayFilterFactory.Config> {

    private final GatewayProperties properties;
    private final GatewayErrorWriter errorWriter;

    public SyncPayloadSizeGatewayFilterFactory(GatewayProperties properties, GatewayErrorWriter errorWriter) {
        super(Config.class);
        this.properties = properties;
        this.errorWriter = errorWriter;
    }

    @Override
    public GatewayFilter apply(Config config) {
        long maxBytes = config.maxBytes() > 0 ? config.maxBytes() : properties.syncMaxBytes();
        return (exchange, chain) -> {
            long contentLength = exchange.getRequest().getHeaders().getContentLength();
            if (contentLength > maxBytes) {
                return rejectTooLarge(exchange);
            }

            return DataBufferUtils.join(exchange.getRequest().getBody(), (int) Math.min(maxBytes + 1, Integer.MAX_VALUE))
                    .flatMap(buffer -> {
                        int size = buffer.readableByteCount();
                        if (size > maxBytes) {
                            DataBufferUtils.release(buffer);
                            return rejectTooLarge(exchange);
                        }
                        byte[] bytes = new byte[size];
                        buffer.read(bytes);
                        DataBufferUtils.release(buffer);

                        ServerHttpRequest decorated = new ServerHttpRequestDecorator(exchange.getRequest()) {
                            @Override
                            public Flux<DataBuffer> getBody() {
                                return Flux.defer(() -> Mono.just(exchange.getResponse().bufferFactory().wrap(bytes)));
                            }
                        };
                        return chain.filter(exchange.mutate().request(decorated).build());
                    })
                    .onErrorResume(ex -> rejectTooLarge(exchange))
                    .switchIfEmpty(Mono.defer(() -> chain.filter(exchange)));
        };
    }

    private Mono<Void> rejectTooLarge(org.springframework.web.server.ServerWebExchange exchange) {
        return errorWriter.write(
                exchange,
                HttpStatus.CONTENT_TOO_LARGE,
                "SYNC_BATCH_TOO_LARGE",
                "Sync upload batch exceeds the 256 KB maximum payload size."
        );
    }

    @RequiredArgsConstructor
    public static class Config {
        private long maxBytes;

        public long maxBytes() {
            return maxBytes;
        }

        public void setMaxBytes(long maxBytes) {
            this.maxBytes = maxBytes;
        }
    }
}
