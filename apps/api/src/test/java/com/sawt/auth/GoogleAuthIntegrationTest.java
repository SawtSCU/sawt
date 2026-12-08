package com.sawt.auth;

import com.sawt.common.exception.ApiException;
import com.sawt.common.security.RateLimitFilter;
import com.sawt.common.security.RequestIdFilter;
import com.sawt.user.UserService;
import com.sawt.user.dto.UserCredentialsView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@TestPropertySource(properties = "sawt.audit.trust-forwarded-for=true")
class GoogleAuthIntegrationTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private RequestIdFilter requestIdFilter;

    @Autowired
    private RateLimitFilter rateLimitFilter;

    @Autowired
    private UserService userService;

    @Autowired
    private OneTimeTokenService oneTimeTokenService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private GoogleIdTokenVerifier googleIdTokenVerifier;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        rateLimitFilter.clearBuckets();
        this.mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(requestIdFilter, rateLimitFilter)
                .apply(springSecurity())
                .build();
    }

    private String googleRequestJson(String idToken, UUID deviceId) {
        return """
                {
                  "idToken": "%s",
                  "device": {
                    "deviceId": "%s",
                    "platform": "android",
                    "name": "Pixel 8",
                    "pushToken": null
                  }
                }
                """.formatted(idToken, deviceId);
    }

    @Test
    @DisplayName("New Google user auto-provisions account, issues tokens, accesses /me, and rotates refresh token")
    void newGoogleUserAutoProvisionsAndCanAccessMeAndRefresh() throws Exception {
        UUID deviceId = UUID.randomUUID();
        when(googleIdTokenVerifier.verify("valid-google-token-1")).thenReturn(new GoogleUserClaims(
                "google-sub-new-1",
                "new.google@example.com",
                true,
                "Sara",
                "Hassan",
                "Sara Hassan",
                "https://lh3.googleusercontent.com/a/sara"
        ));

        MvcResult result = mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(googleRequestJson("valid-google-token-1", deviceId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.data.refreshToken").isNotEmpty())
                .andExpect(jsonPath("$.data.user.email").value("new.google@example.com"))
                .andExpect(jsonPath("$.data.user.firstName").value("Sara"))
                .andExpect(jsonPath("$.data.user.lastName").value("Hassan"))
                .andExpect(jsonPath("$.data.user.pictureUrl").value("https://lh3.googleusercontent.com/a/sara"))
                .andExpect(jsonPath("$.data.user.setupStatus").value("CONNECTION"))
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
        String accessToken = data.get("accessToken").asString();
        String refreshToken = data.get("refreshToken").asString();

        mockMvc.perform(get("/api/v1/me")
                        .header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value("new.google@example.com"));

        String refreshBody = """
                {
                  "refreshToken": "%s",
                  "deviceId": "%s"
                }
                """.formatted(refreshToken, deviceId);

        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(refreshBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.data.refreshToken").isNotEmpty());
    }

    @Test
    @DisplayName("Google user with missing name/picture claims provisions safely with defaults")
    void missingProfileClaimsUseSafeDefaults() throws Exception {
        UUID deviceId = UUID.randomUUID();
        when(googleIdTokenVerifier.verify("minimal-claims-token")).thenReturn(new GoogleUserClaims(
                "google-sub-minimal",
                "minimal.user@example.com",
                true,
                null,
                null,
                null,
                "http://insecure.example.com/pic.png"
        ));

        mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(googleRequestJson("minimal-claims-token", deviceId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.firstName").value("minimal.user"))
                .andExpect(jsonPath("$.data.user.lastName").value("User"))
                .andExpect(jsonPath("$.data.user.pictureUrl").value(org.hamcrest.Matchers.startsWith("https://ui-avatars.com/api/")));
    }

    @Test
    @DisplayName("Returning Google user signs in to the same account without duplicating user")
    void returningGoogleUserSignsInToSameAccount() throws Exception {
        UUID deviceId = UUID.randomUUID();
        when(googleIdTokenVerifier.verify("returning-token")).thenReturn(new GoogleUserClaims(
                "google-sub-returning",
                "returning@example.com",
                true,
                "Ali",
                "Nour",
                "Ali Nour",
                null
        ));

        MvcResult first = mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(googleRequestJson("returning-token", deviceId)))
                .andExpect(status().isOk())
                .andReturn();

        MvcResult second = mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(googleRequestJson("returning-token", deviceId)))
                .andExpect(status().isOk())
                .andReturn();

        String firstUserId = objectMapper.readTree(first.getResponse().getContentAsString())
                .get("data").get("user").get("id").asString();
        String secondUserId = objectMapper.readTree(second.getResponse().getContentAsString())
                .get("data").get("user").get("id").asString();

        assertThat(secondUserId).isEqualTo(firstUserId);
    }

    @Test
    @DisplayName("Existing verified email account auto-links google_sub and keeps password login working")
    void verifiedExistingAccountLinksGoogleSubAndRetainsPassword() throws Exception {
        String signupBody = """
                {
                  "firstName": "Verified",
                  "lastName": "Owner",
                  "email": "verified.link@example.com",
                  "password": "S3cure-password!",
                  "passwordConfirm": "S3cure-password!"
                }
                """;
        mockMvc.perform(post("/api/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupBody))
                .andExpect(status().isCreated());

        UserCredentialsView creds = userService.findCredentialsByEmail("verified.link@example.com").orElseThrow();
        userService.markEmailVerified(creds.userId());

        UUID deviceId = UUID.randomUUID();
        when(googleIdTokenVerifier.verify("link-verified-token")).thenReturn(new GoogleUserClaims(
                "google-sub-linked-1",
                "verified.link@example.com",
                true,
                "Verified",
                "Owner",
                "Verified Owner",
                null
        ));

        mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(googleRequestJson("link-verified-token", deviceId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.id").value(creds.userId().toString()));

        String passwordLoginBody = """
                {
                  "email": "verified.link@example.com",
                  "password": "S3cure-password!",
                  "device": {
                    "deviceId": "%s",
                    "platform": "android",
                    "name": "Pixel 8"
                  }
                }
                """.formatted(deviceId);

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(passwordLoginBody))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("Unverified existing email account links google_sub, clears unverified password, and invalidates verification token")
    void unverifiedExistingAccountPreventsPreHijacking() throws Exception {
        String signupBody = """
                {
                  "firstName": "Pre",
                  "lastName": "Hijack",
                  "email": "prehijack@example.com",
                  "password": "Attacker-password!",
                  "passwordConfirm": "Attacker-password!"
                }
                """;
        mockMvc.perform(post("/api/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupBody))
                .andExpect(status().isCreated());

        UserCredentialsView creds = userService.findCredentialsByEmail("prehijack@example.com").orElseThrow();
        String pendingVerificationToken = oneTimeTokenService.issueToken(
                creds.userId(),
                OneTimeToken.TYPE_EMAIL_VERIFICATION
        );

        UUID deviceId = UUID.randomUUID();
        when(googleIdTokenVerifier.verify("prehijack-google-token")).thenReturn(new GoogleUserClaims(
                "google-sub-real-owner",
                "prehijack@example.com",
                true,
                "Real",
                "Owner",
                "Real Owner",
                null
        ));

        mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(googleRequestJson("prehijack-google-token", deviceId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.id").value(creds.userId().toString()));

        // Attacker's pre-registered password must no longer work
        String attackerLoginBody = """
                {
                  "email": "prehijack@example.com",
                  "password": "Attacker-password!",
                  "device": {
                    "deviceId": "%s",
                    "platform": "android",
                    "name": "Pixel 8"
                  }
                }
                """.formatted(deviceId);

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(attackerLoginBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        // Old verification token must be invalidated
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "token": "%s" }
                                """.formatted(pendingVerificationToken)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OR_EXPIRED_TOKEN"));
    }

    @Test
    @DisplayName("Different google_sub for already-linked email returns 409 GOOGLE_ACCOUNT_CONFLICT")
    void conflictingGoogleSubReturns409() throws Exception {
        UUID deviceId = UUID.randomUUID();
        when(googleIdTokenVerifier.verify("first-sub-token")).thenReturn(new GoogleUserClaims(
                "google-sub-one",
                "conflict@example.com",
                true,
                "One",
                "User",
                "One User",
                null
        ));
        mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(googleRequestJson("first-sub-token", deviceId)))
                .andExpect(status().isOk());

        when(googleIdTokenVerifier.verify("second-sub-token")).thenReturn(new GoogleUserClaims(
                "google-sub-two",
                "conflict@example.com",
                true,
                "Two",
                "User",
                "Two User",
                null
        ));
        mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(googleRequestJson("second-sub-token", deviceId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("GOOGLE_ACCOUNT_CONFLICT"));
    }

    @Test
    @DisplayName("Google-only user cannot log in with password and forgot-password returns generic 200 without audit")
    void googleOnlyUserPasswordLoginAndForgotPassword() throws Exception {
        UUID deviceId = UUID.randomUUID();
        when(googleIdTokenVerifier.verify("google-only-token")).thenReturn(new GoogleUserClaims(
                "google-sub-only",
                "google.only@example.com",
                true,
                "Google",
                "Only",
                "Google Only",
                null
        ));

        mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(googleRequestJson("google-only-token", deviceId)))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "google.only@example.com",
                                  "password": "Any-password!",
                                  "device": {
                                    "deviceId": "%s",
                                    "platform": "android",
                                    "name": "Pixel 8"
                                  }
                                }
                                """.formatted(deviceId)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        Integer beforeResetCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_log WHERE event_type = 'PASSWORD_RESET_REQUESTED'",
                Integer.class
        );

        mockMvc.perform(post("/api/v1/auth/forgot-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "email": "google.only@example.com" }
                                """))
                .andExpect(status().isOk());

        Integer afterResetCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_log WHERE event_type = 'PASSWORD_RESET_REQUESTED'",
                Integer.class
        );
        assertThat(afterResetCount).isEqualTo(beforeResetCount);
    }

    @Test
    @DisplayName("Rejected Google token returns 401 and persists LOGIN_FAILED audit row")
    void rejectedTokenAuditsLoginFailed() throws Exception {
        UUID deviceId = UUID.randomUUID();
        when(googleIdTokenVerifier.verify("bad-google-token"))
                .thenThrow(new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_GOOGLE_TOKEN", "Invalid or expired Google ID token."));

        mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(googleRequestJson("bad-google-token", deviceId)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_GOOGLE_TOKEN"));

        List<String> failedMetadata = jdbcTemplate.queryForList(
                "SELECT metadata::text FROM audit_log WHERE event_type = 'LOGIN_FAILED' ORDER BY id DESC LIMIT 1",
                String.class
        );
        assertThat(failedMetadata).hasSize(1);
        assertThat(failedMetadata.getFirst()).contains("\"provider\"").contains("\"google\"");
        assertThat(failedMetadata.getFirst()).doesNotContain("idToken");
    }

    @Test
    @DisplayName("Missing idToken fails validation with 400 and rate limit triggers 429")
    void validationAndRateLimit() throws Exception {
        mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "idToken": "",
                                  "device": {
                                    "deviceId": "%s",
                                    "platform": "android"
                                  }
                                }
                                """.formatted(UUID.randomUUID())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        when(googleIdTokenVerifier.verify("rate-limit-token"))
                .thenThrow(new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_GOOGLE_TOKEN", "Invalid or expired Google ID token."));

        String body = googleRequestJson("rate-limit-token", UUID.randomUUID());
        // test config has auth-capacity: 25
        for (int i = 0; i < 25; i++) {
            mockMvc.perform(post("/api/v1/auth/google")
                            .header("X-Forwarded-For", "203.0.113.55")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isUnauthorized());
        }

        mockMvc.perform(post("/api/v1/auth/google")
                        .header("X-Forwarded-For", "203.0.113.55")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
    }
}
