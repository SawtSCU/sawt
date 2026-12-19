package com.sawt.common.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * Post-authentication filter enforcing that the subject of a cryptographically valid Access JWT
 * still exists and has {@code status = ACTIVE}. Immediately rejects unexpired tokens belonging to
 * {@code PENDING_DELETION} or hard-deleted accounts with HTTP 401 Unauthorized.
 * <p>
 * Intentionally NOT annotated with {@code @Component}; registered directly inside
 * {@link SecurityConfig} after {@code BearerTokenAuthenticationFilter} so it never executes as a
 * standalone servlet filter before JWT authentication populates {@link SecurityContextHolder}.
 */
@RequiredArgsConstructor
class ActiveUserFilter extends OncePerRequestFilter {

    private final ActiveUserChecker activeUserChecker;
    private final ErrorResponseWriter errorResponseWriter;

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof JwtAuthenticationToken jwtAuth) {
            UUID userId = parseUserId(jwtAuth.getToken().getSubject());
            if (userId == null || !activeUserChecker.isActive(userId)) {
                errorResponseWriter.write(
                        response,
                        HttpStatus.UNAUTHORIZED,
                        "UNAUTHORIZED",
                        "Account is no longer active."
                );
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    private static UUID parseUserId(String subject) {
        if (subject == null || subject.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(subject);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
