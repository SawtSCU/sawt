package com.sawt.common.security;

import tools.jackson.databind.ObjectMapper;
import com.sawt.common.exception.ErrorResponse;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * Spring Security 6 configuration establishing the application's HTTP security boundary.
 * <p>
 * Key security guarantees:
 * <ul>
 *   <li>Stateless session management ({@link SessionCreationPolicy#STATELESS}) with CSRF disabled for Bearer-token authentication.</li>
 *   <li>Pre-authentication rate limiting via {@link RateLimitFilter} against brute-force attacks.</li>
 *   <li>Explicit permit-list for public auth/actuator/documentation paths, with a fail-closed {@code anyRequest().denyAll()} catch-all.</li>
 *   <li>OAuth2 Resource Server configuration validating signed JWTs via {@link JwtService#jwtDecoder()}.</li>
 *   <li>Uniform JSON error responses adhering to the {@link ErrorResponse} contract for 401 and 403 status codes.</li>
 * </ul>
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final ObjectMapper objectMapper;
    private final RateLimitFilter rateLimitFilter;
    private final SyncPayloadSizeFilter syncPayloadSizeFilter;

    public SecurityConfig(
            ObjectMapper objectMapper,
            RateLimitFilter rateLimitFilter,
            SyncPayloadSizeFilter syncPayloadSizeFilter
    ) {
        this.objectMapper = objectMapper;
        this.rateLimitFilter = rateLimitFilter;
        this.syncPayloadSizeFilter = syncPayloadSizeFilter;
    }

    /**
     * Declares the main Spring Security filter chain for incoming HTTP requests.
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(rateLimitFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(syncPayloadSizeFilter, UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth
                        // Public system health checks and OpenAPI / Swagger documentation
                        .requestMatchers(
                                "/actuator/health",
                                "/actuator/info",
                                "/swagger-ui.html",
                                "/swagger-ui/**",
                                "/v3/api-docs",
                                "/v3/api-docs/**",
                                // Public authentication, registration, and recovery flows
                                "/api/v1/auth/signup",
                                "/api/v1/auth/login",
                                "/api/v1/auth/google",
                                "/api/v1/auth/refresh",
                                "/api/v1/auth/verify-email",
                                "/api/v1/auth/resend-verification",
                                "/api/v1/auth/forgot-password",
                                "/api/v1/auth/reset-password")
                        .permitAll()
                        .requestMatchers(HttpMethod.GET, "/.well-known/jwks.json")
                        .permitAll()
                        // Authenticated user operations requiring valid JWT Bearer token
                        .requestMatchers(
                                "/api/v1/auth/logout",
                                "/api/v1/me",
                                "/api/v1/users/me/**",
                                "/api/v1/sync/upload")
                        .authenticated()
                        // Fail-closed default: block any unmapped endpoints by default
                        .anyRequest().denyAll())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> {
                        })
                        .authenticationEntryPoint(customAuthEntryPoint())
                        .accessDeniedHandler(customAccessDeniedHandler()))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(customAuthEntryPoint())
                        .accessDeniedHandler(customAccessDeniedHandler()))
                .build();
    }

    /**
     * Handles unauthenticated requests by returning a standard 401 Unauthorized JSON error envelope.
     */
    private AuthenticationEntryPoint customAuthEntryPoint() {
        return (request, response, authException) -> {
            String requestId = RequestIdFilter.getCurrentRequestId();
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);

            ErrorResponse error = new ErrorResponse(
                    "UNAUTHORIZED",
                    "Full authentication is required to access this resource.",
                    requestId);
            response.getWriter().write(objectMapper.writeValueAsString(error));
        };
    }

    /**
     * Handles access denied situations by returning a standard 403 Forbidden JSON error envelope.
     */
    private AccessDeniedHandler customAccessDeniedHandler() {
        return (request, response, accessDeniedException) -> {
            String requestId = RequestIdFilter.getCurrentRequestId();
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);

            ErrorResponse error = new ErrorResponse("FORBIDDEN", "Access denied.", requestId);
            response.getWriter().write(objectMapper.writeValueAsString(error));
        };
    }
}
