package com.sawt.common.security;

import com.sawt.common.audit.AuditEventType;
import com.sawt.common.audit.AuditService;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Servlet filter providing IP-based token-bucket rate limiting for sensitive
 * authentication endpoints.
 * <p>
 * Leverages Bucket4j to guard against credential stuffing, brute-force login
 * attempts, and enumeration.
 * When a client exceeds capacity, returns HTTP 429 Too Many Requests with a
 * {@code Retry-After} header
 * and records an independent security audit event via
 * {@link AuditService#logIndependent}.
 */
@Component
@EnableConfigurationProperties(RateLimitProperties.class)
@RequiredArgsConstructor
public class RateLimitFilter extends OncePerRequestFilter {

    /** Endpoints subject to strict rate-limiting policies. */
    private static final Set<String> RATE_LIMITED_PATHS = Set.of(
            "/api/v1/auth/signup",
            "/api/v1/auth/login",
            "/api/v1/auth/google",
            "/api/v1/auth/refresh",
            "/api/v1/auth/forgot-password",
            "/api/v1/auth/resend-verification",
            "/api/v1/auth/cancel-deletion");

    private final RateLimitProperties properties;
    private final AuditService auditService;
    private final ClientIpResolver clientIpResolver;
    private final ErrorResponseWriter errorResponseWriter;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    /**
     * Determines whether the current request is exempt from rate limiting.
     * Bypasses the filter if rate limiting is globally disabled or if the URI is
     * not in {@link #RATE_LIMITED_PATHS}.
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.enabled()) {
            return true;
        }
        return !RATE_LIMITED_PATHS.contains(request.getRequestURI());
    }

    /**
     * Enforces the token-bucket rate limit against the client IP and requested
     * endpoint.
     */
    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String clientIp = clientIpResolver.resolve(request);
        String key = clientIp + ":" + request.getRequestURI();
        Bucket bucket = buckets.computeIfAbsent(key, k -> createBucket());

        ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);
        if (probe.isConsumed()) {
            filterChain.doFilter(request, response);
            return;
        }

        // Calculate whole seconds until the bucket will have at least 1 token available
        long waitForRefillSeconds = Math.max(1, TimeUnit.NANOSECONDS.toSeconds(probe.getNanosToWaitForRefill()));

        // Log security audit event in a standalone transaction so it commits even
        // though the request is rejected
        auditService.logIndependent(AuditEventType.RATE_LIMIT_EXCEEDED, null, Map.of("path", request.getRequestURI()));

        response.setHeader("Retry-After", String.valueOf(waitForRefillSeconds));
        errorResponseWriter.write(
                response,
                HttpStatus.TOO_MANY_REQUESTS,
                "RATE_LIMITED",
                "Too many requests. Please try again later.");
    }

    /**
     * Clears all in-memory token buckets; primarily utilized by automated
     * integration tests.
     */
    public void clearBuckets() {
        buckets.clear();
    }

    /**
     * Creates a new token bucket with greedy refill based on configured capacity
     * and duration.
     */
    private Bucket createBucket() {
        Bandwidth limit = Bandwidth.builder()
                .capacity(properties.authCapacity())
                .refillGreedy(properties.authCapacity(), Duration.ofSeconds(properties.authRefillSeconds()))
                .build();
        return Bucket.builder().addLimit(limit).build();
    }
}
