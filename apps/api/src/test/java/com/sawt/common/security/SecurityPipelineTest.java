package com.sawt.common.security;

import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import com.sawt.common.exception.ApiException;
import com.sawt.user.UserService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
    "sawt.jwt.issuer=sawt-api",
    "sawt.jwt.audience=sawt-clients",
    "sawt.jwt.access-token-ttl-seconds=900",
    "sawt.jwt.allow-ephemeral-key=true"
})
@Import(SecurityPipelineTest.TestEndpointController.class)
class SecurityPipelineTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private RequestIdFilter requestIdFilter;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private UserService userService;

    private MockMvc mockMvc;

    private UUID createActiveUserId() {
        return userService.createAccountIfNotExists(
                "Security", "Test", "sec-" + UUID.randomUUID() + "@example.com", "hashed-pw"
        ).orElseThrow();
    }

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(context)
            .addFilters(requestIdFilter)
            .apply(springSecurity())
            .build();
    }

    // Dummy test endpoints mapping under existing allowed path pattern /api/v1/users/me/**
    @RestController
    static class TestEndpointController {

        record DummyRequest(@NotBlank(message = "Field name cannot be blank") String name) {}

        @PostMapping("/api/v1/users/me/validate-test")
        public Map<String, String> validateTest(@RequestBody @Valid DummyRequest req) {
            return Map.of("status", "ok");
        }

        @GetMapping("/api/v1/users/me/test-protected")
        public Map<String, Object> protectedMe(@AuthenticationPrincipal Jwt jwt) {
            return Map.of("userId", jwt.getSubject());
        }

        @GetMapping("/api/v1/users/me/conflict")
        public void triggerCustomError() {
            throw new ApiException(HttpStatus.CONFLICT, "CUSTOM_CONFLICT", "Conflict detected.");
        }
    }

    @Test
    @DisplayName("Public endpoint should allow unauthenticated access")
    void publicEndpointAllowsUnauthenticatedAccess() throws Exception {
        mockMvc.perform(get("/actuator/health"))
            .andExpect(status().isOk())
            .andExpect(header().exists("X-Request-Id"));
    }

    @Test
    @DisplayName("Protected endpoint without token should return 401 UNAUTHORIZED in flat format")
    void protectedEndpointWithoutTokenReturns401() throws Exception {
        mockMvc.perform(get("/api/v1/me"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
            .andExpect(jsonPath("$.message").value("Full authentication is required to access this resource."))
            .andExpect(jsonPath("$.requestId").isNotEmpty());
    }

    @Test
    @DisplayName("Protected endpoint with valid Bearer JWT should succeed")
    void protectedEndpointWithValidTokenSucceeds() throws Exception {
        UUID userId = createActiveUserId();
        String token = jwtService.issueAccessToken(userId);

        mockMvc.perform(get("/api/v1/users/me/test-protected")
                .header("Authorization", "Bearer " + token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.userId").value(userId.toString()));
    }

    @Test
    @DisplayName("Invalid request body should return 400 VALIDATION_FAILED with field details")
    void invalidRequestBodyReturnsValidationFailed() throws Exception {
        UUID userId = createActiveUserId();
        String token = jwtService.issueAccessToken(userId);

        mockMvc.perform(post("/api/v1/users/me/validate-test")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
            .andExpect(jsonPath("$.details[0].field").value("name"))
            .andExpect(jsonPath("$.requestId").isNotEmpty());
    }

    @Test
    @DisplayName("Custom ApiException on authenticated route should format to flat OpenAPI ErrorResponse")
    void customApiExceptionFormatsProperly() throws Exception {
        UUID userId = createActiveUserId();
        String token = jwtService.issueAccessToken(userId);

        mockMvc.perform(get("/api/v1/users/me/conflict")
                .header("Authorization", "Bearer " + token))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("CUSTOM_CONFLICT"))
            .andExpect(jsonPath("$.message").value("Conflict detected."))
            .andExpect(jsonPath("$.requestId").isNotEmpty());
    }

    @Test
    @DisplayName("Unlisted route should be denied by default (403 FORBIDDEN)")
    void unlistedRouteIsDeniedByDefault() throws Exception {
        UUID userId = createActiveUserId();
        String token = jwtService.issueAccessToken(userId);

        mockMvc.perform(get("/api/v1/unlisted-route")
                .header("Authorization", "Bearer " + token))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    @DisplayName("GET /.well-known/jwks.json should be public, cached, and verify minted RS256 tokens")
    void jwksEndpointIsPublicAndVerifiesMintedToken() throws Exception {
        String jwksJson = mockMvc.perform(get("/.well-known/jwks.json"))
            .andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "max-age=300, public"))
            .andExpect(jsonPath("$.keys[0].kty").value("RSA"))
            .andExpect(jsonPath("$.keys[0].use").value("sig"))
            .andExpect(jsonPath("$.keys[0].alg").value("RS256"))
            .andExpect(jsonPath("$.keys[0].kid").isNotEmpty())
            .andExpect(jsonPath("$.keys[0].d").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();

        String token = jwtService.issueAccessToken(UUID.randomUUID());
        SignedJWT parsedJwt = SignedJWT.parse(token);
        JWKSet jwkSet = JWKSet.parse(jwksJson);
        RSAKey publicKey = (RSAKey) jwkSet.getKeyByKeyId(parsedJwt.getHeader().getKeyID());

        assertThat(publicKey).isNotNull();
        assertThat(publicKey.isPrivate()).isFalse();
        assertThat(parsedJwt.verify(new RSASSAVerifier(publicKey))).isTrue();
    }

    @Test
    @DisplayName("POST /.well-known/jwks.json should be denied by fail-closed security config")
    void jwksPostIsDenied() throws Exception {
        UUID userId = createActiveUserId();
        String token = jwtService.issueAccessToken(userId);

        mockMvc.perform(post("/.well-known/jwks.json")
                .header("Authorization", "Bearer " + token))
            .andExpect(status().isForbidden());
    }
}
