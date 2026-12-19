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
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Post-authentication per-user token-bucket rate limiter keyed by JWT {@code sub}.
 * Enforces:
 * <ul>
 *   <li>{@code POST /api/v1/sync/upload}: 60 requests/minute per user (configurable)</li>
 *   <li>{@code DELETE /api/v1/users/me}: 3 requests/hour per user (configurable)</li>
 * </ul>
 * Intentionally NOT annotated with {@code @Component}; registered directly inside
 * {@link SecurityConfig} after {@link ActiveUserFilter} so {@link SecurityContextHolder}
 * contains the verified JWT principal.
 */
@RequiredArgsConstructor
public class PostAuthRateLimitFilter extends OncePerRequestFilter {

    private static final String SYNC_UPLOAD_PATH = "/api/v1/sync/upload";
    private static final String ACCOUNT_DELETE_PATH = "/api/v1/users/me";

    private final RateLimitProperties properties;
    private final AuditService auditService;
    private final ErrorResponseWriter errorResponseWriter;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.enabled()) {
            return true;
        }
        return resolvePolicy(request) == null;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        Policy policy = resolvePolicy(request);
        if (!(auth instanceof JwtAuthenticationToken jwtAuth) || policy == null) {
            filterChain.doFilter(request, response);
            return;
        }

        String subject = jwtAuth.getToken().getSubject();
        String key = subject + ":" + policy.name();
        Bucket bucket = buckets.computeIfAbsent(key, k -> createBucket(policy));

        ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);
        if (probe.isConsumed()) {
            filterChain.doFilter(request, response);
            return;
        }

        long waitForRefillSeconds = Math.max(1, TimeUnit.NANOSECONDS.toSeconds(probe.getNanosToWaitForRefill()));
        UUID userId = tryParseUuid(subject);
        auditService.logIndependent(
                AuditEventType.RATE_LIMIT_EXCEEDED,
                userId,
                Map.of("path", request.getRequestURI(), "scope", "user")
        );

        response.setHeader("Retry-After", String.valueOf(waitForRefillSeconds));
        errorResponseWriter.write(
                response,
                HttpStatus.TOO_MANY_REQUESTS,
                "RATE_LIMITED",
                "Too many requests. Please try again later."
        );
    }

    /** Clears all in-memory per-user token buckets (for integration tests). */
    public void clearBuckets() {
        buckets.clear();
    }

    private Policy resolvePolicy(HttpServletRequest request) {
        String method = request.getMethod();
        String uri = request.getRequestURI();
        if (HttpMethod.POST.matches(method) && SYNC_UPLOAD_PATH.equals(uri)) {
            return new Policy("SYNC_UPLOAD", properties.syncUploadCapacity(), properties.syncUploadRefillSeconds());
        }
        if (HttpMethod.DELETE.matches(method) && ACCOUNT_DELETE_PATH.equals(uri)) {
            return new Policy("ACCOUNT_DELETE", properties.accountDeleteCapacity(), properties.accountDeleteRefillSeconds());
        }
        return null;
    }

    private static Bucket createBucket(Policy policy) {
        Bandwidth limit = Bandwidth.builder()
                .capacity(policy.capacity())
                .refillGreedy(policy.capacity(), Duration.ofSeconds(policy.refillSeconds()))
                .build();
        return Bucket.builder().addLimit(limit).build();
    }

    private static UUID tryParseUuid(String value) {
        try {
            return value == null ? null : UUID.fromString(value);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private record Policy(String name, int capacity, int refillSeconds) {}
}
