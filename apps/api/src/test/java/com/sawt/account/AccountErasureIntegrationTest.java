package com.sawt.account;

import com.sawt.auth.GoogleIdTokenVerifier;
import com.sawt.auth.GoogleUserClaims;
import com.sawt.common.security.PostAuthRateLimitFilter;
import com.sawt.common.security.RateLimitFilter;
import com.sawt.common.security.RequestIdFilter;
import com.sawt.user.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
class AccountErasureIntegrationTest {

    private static final String PASSWORD = "StrongPassword!123";

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private RequestIdFilter requestIdFilter;

    @Autowired
    private RateLimitFilter rateLimitFilter;

    @Autowired
    private PostAuthRateLimitFilter postAuthRateLimitFilter;

    @Autowired
    private UserService userService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private AccountErasurePurgeJob purgeJob;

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
        postAuthRateLimitFilter.clearBuckets();
        this.mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(requestIdFilter, rateLimitFilter)
                .apply(springSecurity())
                .build();
    }

    @Test
    @DisplayName("Password account: schedule deletion, block JWT & login, cancel, re-login")
    void passwordDeletionAndCancellationFlow() throws Exception {
        String email = "erase-" + UUID.randomUUID() + "@example.com";
        UUID deviceId = UUID.randomUUID();
        UUID userId = createVerifiedPasswordUser(email);

        JsonNode loginData = loginPassword(email, PASSWORD, deviceId);
        String accessToken = loginData.get("accessToken").asString();
        String refreshToken = loginData.get("refreshToken").asString();

        // Seed a pending outbox row tagged with userId to confirm it gets cancelled
        UUID pendingOutboxId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO event_outbox (id, user_id, event_type, routing_key, payload, status, attempts, next_attempt_at)
                VALUES (?, ?, 'NotificationRequested', 'email.password_reset', '{"to":"x"}'::jsonb, 'PENDING', 0, now())
                """, pendingOutboxId, userId);

        // Wrong password returns 401
        mockMvc.perform(delete("/api/v1/users/me")
                        .header("Authorization", "Bearer " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"password": "WrongPassword!999"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        // Valid request schedules deletion and returns 202
        mockMvc.perform(delete("/api/v1/users/me")
                        .header("Authorization", "Bearer " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"password": "%s"}
                                """.formatted(PASSWORD)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING_DELETION"))
                .andExpect(jsonPath("$.deleteAfter").isNotEmpty());

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM users WHERE id = ?", String.class, userId))
                .isEqualTo("PENDING_DELETION");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM erasure_requests WHERE user_ref = ?", String.class, userId))
                .isEqualTo("SCHEDULED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM event_outbox WHERE id = ?", String.class, pendingOutboxId))
                .isEqualTo("DEAD");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM event_outbox WHERE routing_key = 'email.account_deletion_scheduled' AND status = 'PENDING' AND user_id IS NULL",
                Integer.class))
                .isGreaterThanOrEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM refresh_tokens WHERE user_id = ? AND revoked_at IS NULL", Integer.class, userId))
                .isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_log WHERE user_id = ? AND event_type = 'ACCOUNT_ERASE_REQUESTED'",
                Integer.class, userId))
                .isEqualTo(1);

        // Unexpired JWT is immediately blocked by ActiveUserFilter
        mockMvc.perform(get("/api/v1/me")
                        .header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"deviceId":"%s","operations":[]}
                                """.formatted(deviceId)))
                .andExpect(status().isUnauthorized());

        // Refresh token was revoked
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"refreshToken": "%s", "deviceId": "%s"}
                                """.formatted(refreshToken, deviceId)))
                .andExpect(status().isUnauthorized());

        // Login with correct password returns 403 ACCOUNT_PENDING_DELETION with metadata.deleteAfter
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginJson(email, PASSWORD, deviceId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_PENDING_DELETION"))
                .andExpect(jsonPath("$.metadata.deleteAfter").isNotEmpty());

        // Cancel deletion restores ACTIVE and marks ledger CANCELLED
        mockMvc.perform(post("/api/v1/auth/cancel-deletion")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email": "%s", "password": "%s"}
                                """.formatted(email, PASSWORD)))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM users WHERE id = ?", String.class, userId))
                .isEqualTo("ACTIVE");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM erasure_requests WHERE user_ref = ?", String.class, userId))
                .isEqualTo("CANCELLED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_log WHERE user_id = ? AND event_type = 'ACCOUNT_ERASE_CANCELLED'",
                Integer.class, userId))
                .isEqualTo(1);

        // Cancelling an ACTIVE account returns 409
        mockMvc.perform(post("/api/v1/auth/cancel-deletion")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email": "%s", "password": "%s"}
                                """.formatted(email, PASSWORD)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ACCOUNT_NOT_PENDING_DELETION"));

        // User can sign in again normally
        loginPassword(email, PASSWORD, deviceId);
    }

    @Test
    @DisplayName("Google-only account: delete and cancel with Google ID token")
    void googleDeletionAndCancellationFlow() throws Exception {
        String sub = "google-sub-" + UUID.randomUUID();
        String email = "google-erase-" + UUID.randomUUID() + "@example.com";
        String idToken = "valid-google-token-" + UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();

        when(googleIdTokenVerifier.verify(idToken)).thenReturn(
                new GoogleUserClaims(sub, email, true, "Sara", "Ali", "Sara Ali", null)
        );

        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "idToken": "%s",
                                  "device": {"deviceId": "%s", "platform": "android", "name": "Pixel"}
                                }
                                """.formatted(idToken, deviceId)))
                .andExpect(status().isOk())
                .andReturn();
        String accessToken = objectMapper.readTree(loginResult.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();

        mockMvc.perform(delete("/api/v1/users/me")
                        .header("Authorization", "Bearer " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"googleIdToken": "%s"}
                                """.formatted(idToken)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("PENDING_DELETION"));

        // Subsequent Google login returns 403 ACCOUNT_PENDING_DELETION
        mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "idToken": "%s",
                                  "device": {"deviceId": "%s", "platform": "android", "name": "Pixel"}
                                }
                                """.formatted(idToken, deviceId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_PENDING_DELETION"))
                .andExpect(jsonPath("$.metadata.deleteAfter").isNotEmpty());

        // Cancel with Google ID token restores account
        mockMvc.perform(post("/api/v1/auth/cancel-deletion")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"googleIdToken": "%s"}
                                """.formatted(idToken)))
                .andExpect(status().isOk());

        // Google login succeeds again
        mockMvc.perform(post("/api/v1/auth/google")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "idToken": "%s",
                                  "device": {"deviceId": "%s", "platform": "android", "name": "Pixel"}
                                }
                                """.formatted(idToken, deviceId)))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("Purge job hard-deletes all V1+V2 rows (live + tombstones), anonymizes audit, completes ledger")
    void purgeJobCascadesAllTablesAndCompletesLedger() throws Exception {
        String email = "purge-" + UUID.randomUUID() + "@example.com";
        UUID deviceId = UUID.randomUUID();
        UUID userId = createVerifiedPasswordUser(email);

        JsonNode loginData = loginPassword(email, PASSWORD, deviceId);
        String accessToken = loginData.get("accessToken").asString();

        // Seed rows across all 5 synced tables (including a tombstone contact)
        UUID groupId = UUID.randomUUID();
        UUID phraseId = UUID.randomUUID();
        UUID liveContactId = UUID.randomUUID();
        UUID tombstonedContactId = UUID.randomUUID();
        Instant now = Instant.now();

        jdbcTemplate.update("""
                INSERT INTO phrase_groups (id, user_id, name, sort_order, client_updated_at, last_modified_device_id)
                VALUES (?, ?, 'Doctor', 0, ?, ?)
                """, groupId, userId, Timestamp.from(now), deviceId);
        jdbcTemplate.update("""
                INSERT INTO favorite_phrases (id, user_id, group_id, text, sort_order, client_updated_at, last_modified_device_id)
                VALUES (?, ?, ?, 'I need help', 0, ?, ?)
                """, phraseId, userId, groupId, Timestamp.from(now), deviceId);
        jdbcTemplate.update("""
                INSERT INTO user_settings (id, user_id, haptics_enabled, preferences, client_updated_at, last_modified_device_id)
                VALUES (?, ?, true, '{}'::jsonb, ?, ?)
                """, userId, userId, Timestamp.from(now), deviceId);
        jdbcTemplate.update("""
                INSERT INTO emergency_config (id, user_id, message_text, sms_enabled, gps_enabled, countdown_seconds, gesture_enabled, client_updated_at, last_modified_device_id)
                VALUES (?, ?, 'SOS', true, true, 10, true, ?, ?)
                """, userId, userId, Timestamp.from(now), deviceId);
        jdbcTemplate.update("""
                INSERT INTO emergency_contacts (id, user_id, name, phone, priority, client_updated_at, last_modified_device_id)
                VALUES (?, ?, 'Mom', '+201000000000', 1, ?, ?)
                """, liveContactId, userId, Timestamp.from(now), deviceId);
        jdbcTemplate.update("""
                INSERT INTO emergency_contacts (id, user_id, name, phone, priority, client_updated_at, deleted_at, last_modified_device_id)
                VALUES (?, ?, NULL, NULL, 2, ?, ?, ?)
                """, tombstonedContactId, userId, Timestamp.from(now), Timestamp.from(now), deviceId);

        mockMvc.perform(delete("/api/v1/users/me")
                        .header("Authorization", "Bearer " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"password": "%s"}
                                """.formatted(PASSWORD)))
                .andExpect(status().isAccepted());

        // Advance delete_after into the past and trigger the purge job
        Instant past = Instant.now().minus(1, ChronoUnit.DAYS);
        jdbcTemplate.update("UPDATE users SET delete_after = ? WHERE id = ?", Timestamp.from(past), userId);
        jdbcTemplate.update("UPDATE erasure_requests SET delete_after = ? WHERE user_ref = ?", Timestamp.from(past), userId);

        int completedBefore = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM event_outbox WHERE routing_key = 'email.account_deletion_completed'",
                Integer.class);

        purgeJob.runPurgeBatch();

        // All user-owned tables are purged
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM users WHERE id = ?", Integer.class, userId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM user_profiles WHERE user_id = ?", Integer.class, userId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM devices WHERE user_id = ?", Integer.class, userId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM refresh_tokens WHERE user_id = ?", Integer.class, userId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM phrase_groups WHERE user_id = ?", Integer.class, userId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM favorite_phrases WHERE user_id = ?", Integer.class, userId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM user_settings WHERE user_id = ?", Integer.class, userId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM emergency_config WHERE user_id = ?", Integer.class, userId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM emergency_contacts WHERE user_id = ?", Integer.class, userId)).isZero();

        // Deletion ledger survived and is COMPLETED with all 3 step outcomes
        String ledgerStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM erasure_requests WHERE user_ref = ?", String.class, userId);
        String stepsJson = jdbcTemplate.queryForObject(
                "SELECT steps::text FROM erasure_requests WHERE user_ref = ?", String.class, userId);
        assertThat(ledgerStatus).isEqualTo("COMPLETED");
        assertThat(stepsJson).contains("\"outbox\"").contains("\"session\"").contains("\"postgres\"");

        // Anonymized ACCOUNT_ERASED audit event written with user_id = NULL
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event_type = 'ACCOUNT_ERASED' AND user_id IS NULL",
                Integer.class))
                .isGreaterThanOrEqualTo(1);

        // Final confirmation email enqueued with user_id = NULL
        int completedAfter = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM event_outbox WHERE routing_key = 'email.account_deletion_completed' AND user_id IS NULL",
                Integer.class);
        assertThat(completedAfter).isEqualTo(completedBefore + 1);

        // Email can be re-registered after hard delete
        assertThat(userService.createAccountIfNotExists("New", "User", email, passwordEncoder.encode(PASSWORD)))
                .isPresent();
    }

    @Test
    @DisplayName("DELETE /api/v1/users/me enforces per-user rate limit (3/hr)")
    void deleteAccountRateLimitEnforced() throws Exception {
        String email = "rl-erase-" + UUID.randomUUID() + "@example.com";
        UUID deviceId = UUID.randomUUID();
        createVerifiedPasswordUser(email);
        String accessToken = loginPassword(email, PASSWORD, deviceId).get("accessToken").asString();

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(delete("/api/v1/users/me")
                            .header("Authorization", "Bearer " + accessToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"password": "WrongPassword!999"}
                                    """))
                    .andExpect(status().isUnauthorized());
        }

        mockMvc.perform(delete("/api/v1/users/me")
                        .header("Authorization", "Bearer " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"password": "WrongPassword!999"}
                                """))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
    }

    private UUID createVerifiedPasswordUser(String email) {
        UUID userId = userService.createAccountIfNotExists(
                "Test", "User", email, passwordEncoder.encode(PASSWORD)
        ).orElseThrow();
        userService.markEmailVerified(userId);
        return userId;
    }

    private JsonNode loginPassword(String email, String password, UUID deviceId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginJson(email, password, deviceId)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }

    private static String loginJson(String email, String password, UUID deviceId) {
        return """
                {
                  "email": "%s",
                  "password": "%s",
                  "device": {
                    "deviceId": "%s",
                    "platform": "android",
                    "name": "Pixel 8"
                  }
                }
                """.formatted(email, password, deviceId);
    }
}
