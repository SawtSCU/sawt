package com.sawt.sync;

import com.sawt.common.security.JwtService;
import com.sawt.common.security.RequestIdFilter;
import com.sawt.user.UserService;
import com.sawt.user.dto.DeviceRegistrationCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
class SyncUploadIntegrationTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private RequestIdFilter requestIdFilter;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private UserService userService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private MockMvc mockMvc;
    private UUID userId;
    private UUID deviceId;
    private String token;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(requestIdFilter)
                .apply(springSecurity())
                .build();

        String email = "sync-" + UUID.randomUUID() + "@example.com";
        this.userId = userService.createAccountIfNotExists("Omar", "Ahmed", email, "hash").orElseThrow();
        this.deviceId = UUID.randomUUID();
        userService.registerOrUpdateDevice(
                userId, new DeviceRegistrationCommand(deviceId, "android", "Pixel 8", null));
        this.token = jwtService.issueAccessToken(userId);
    }

    @Test
    @DisplayName("Should upsert all five synced entities in one atomic batch")
    void shouldUpsertAllFiveEntities() throws Exception {
        UUID groupId = UUID.randomUUID();
        UUID phraseId = UUID.randomUUID();
        UUID contactId = UUID.randomUUID();
        String ts = Instant.now().toString();

        String body = """
                {
                  "deviceId": "%s",
                  "operations": [
                    {
                      "entity": "phrase_groups",
                      "id": "%s",
                      "op": "UPSERT",
                      "clientUpdatedAt": "%s",
                      "data": { "name": "Doctor", "sortOrder": 1 }
                    },
                    {
                      "entity": "favorite_phrases",
                      "id": "%s",
                      "op": "UPSERT",
                      "clientUpdatedAt": "%s",
                      "data": { "groupId": "%s", "text": "السلام عليكم", "quickCall": true, "sortOrder": 0 }
                    },
                    {
                      "entity": "user_settings",
                      "id": "%s",
                      "op": "UPSERT",
                      "clientUpdatedAt": "%s",
                      "data": { "historyRecordingEnabled": true, "storageMode": "FULL_DIALOGUE", "hapticsEnabled": false, "preferences": { "theme": "dark" } }
                    },
                    {
                      "entity": "emergency_config",
                      "id": "%s",
                      "op": "UPSERT",
                      "clientUpdatedAt": "%s",
                      "data": { "messageText": "Need help!", "smsEnabled": true, "gpsEnabled": true, "countdownSeconds": 5, "gestureEnabled": true }
                    },
                    {
                      "entity": "emergency_contacts",
                      "id": "%s",
                      "op": "UPSERT",
                      "clientUpdatedAt": "%s",
                      "data": { "name": "Caregiver", "phone": "+201000000000", "priority": 1 }
                    }
                  ]
                }
                """.formatted(deviceId, groupId, ts, phraseId, ts, groupId, userId, ts, userId, ts, contactId, ts);

        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(5))
                .andExpect(jsonPath("$.results[0].status").value("APPLIED"))
                .andExpect(jsonPath("$.results[4].status").value("APPLIED"));
    }

    @Test
    @DisplayName("Should enforce LWW, idempotent replay, tombstone PII nulling, and resurrection")
    void shouldHandleLwwTombstonesAndResurrection() throws Exception {
        UUID contactId = UUID.randomUUID();
        Instant t1 = Instant.now().minus(10, ChronoUnit.MINUTES);
        Instant t2 = Instant.now().minus(5, ChronoUnit.MINUTES);
        Instant t3 = Instant.now().minus(1, ChronoUnit.MINUTES);

        String createBody = """
                {
                  "deviceId": "%s",
                  "operations": [
                    {
                      "entity": "emergency_contacts",
                      "id": "%s",
                      "op": "UPSERT",
                      "clientUpdatedAt": "%s",
                      "data": { "name": "Mona", "phone": "+201111111111", "priority": 1 }
                    }
                  ]
                }
                """.formatted(deviceId, contactId, t1);

        // Create + Idempotent Replay
        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].status").value("APPLIED"));

        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].status").value("APPLIED"));

        // Tombstone at t2 -> nulls name & phone immediately
        String deleteBody = """
                {
                  "deviceId": "%s",
                  "operations": [
                    { "entity": "emergency_contacts", "id": "%s", "op": "DELETE", "clientUpdatedAt": "%s" }
                  ]
                }
                """.formatted(deviceId, contactId, t2);

        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(deleteBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].status").value("APPLIED"));

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT name, phone, deleted_at FROM emergency_contacts WHERE id = ?", contactId);
        assertThat(row.get("name")).isNull();
        assertThat(row.get("phone")).isNull();
        assertThat(row.get("deleted_at")).isNotNull();

        // Stale edit at t1 after tombstone -> STALE, stays deleted
        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].status").value("STALE"));

        // Newer edit at t3 -> resurrects contact
        String resurrectBody = """
                {
                  "deviceId": "%s",
                  "operations": [
                    {
                      "entity": "emergency_contacts",
                      "id": "%s",
                      "op": "UPSERT",
                      "clientUpdatedAt": "%s",
                      "data": { "name": "Mona Restored", "phone": "+201222222222", "priority": 2 }
                    }
                  ]
                }
                """.formatted(deviceId, contactId, t3);

        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(resurrectBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].status").value("APPLIED"));

        Map<String, Object> resurrected = jdbcTemplate.queryForMap(
                "SELECT name, phone, deleted_at FROM emergency_contacts WHERE id = ?", contactId);
        assertThat(resurrected.get("name")).isEqualTo("Mona Restored");
        assertThat(resurrected.get("deleted_at")).isNull();
    }

    @Test
    @DisplayName("Should deduplicate intra-batch operations and return one result per (entity, id)")
    void shouldDeduplicateIntraBatchOperations() throws Exception {
        UUID groupId = UUID.randomUUID();
        Instant t1 = Instant.now().minus(2, ChronoUnit.MINUTES);
        Instant t2 = Instant.now().minus(1, ChronoUnit.MINUTES);

        String body = """
                {
                  "deviceId": "%s",
                  "operations": [
                    {
                      "entity": "phrase_groups",
                      "id": "%s",
                      "op": "UPSERT",
                      "clientUpdatedAt": "%s",
                      "data": { "name": "Old Name", "sortOrder": 0 }
                    },
                    {
                      "entity": "phrase_groups",
                      "id": "%s",
                      "op": "UPSERT",
                      "clientUpdatedAt": "%s",
                      "data": { "name": "Winning Name", "sortOrder": 1 }
                    }
                  ]
                }
                """.formatted(deviceId, groupId, t1, groupId, t2);

        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(1))
                .andExpect(jsonPath("$.results[0].status").value("APPLIED"));

        String storedName = jdbcTemplate.queryForObject(
                "SELECT name FROM phrase_groups WHERE id = ?", String.class, groupId);
        assertThat(storedName).isEqualTo("Winning Name");
    }

    @Test
    @DisplayName("Should reject foreign device, cross-user ID collision, unknown entity, singleton mismatch, and deleted user")
    void shouldEnforceSecurityAndValidationGuards() throws Exception {
        UUID otherUserId = userService.createAccountIfNotExists(
                "Other", "User", "other-" + UUID.randomUUID() + "@example.com", "hash").orElseThrow();
        UUID otherDeviceId = UUID.randomUUID();
        userService.registerOrUpdateDevice(
                otherUserId, new DeviceRegistrationCommand(otherDeviceId, "android", "Pixel 9", null));
        String otherToken = jwtService.issueAccessToken(otherUserId);

        UUID sharedGroupId = UUID.randomUUID();
        String ts = Instant.now().toString();

        // Other user creates group
        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + otherToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deviceId": "%s",
                                  "operations": [
                                    { "entity": "phrase_groups", "id": "%s", "op": "UPSERT", "clientUpdatedAt": "%s", "data": { "name": "Private" } }
                                  ]
                                }
                                """.formatted(otherDeviceId, sharedGroupId, ts)))
                .andExpect(status().isOk());

        // Current user probes same group ID -> 403
        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deviceId": "%s",
                                  "operations": [
                                    { "entity": "phrase_groups", "id": "%s", "op": "UPSERT", "clientUpdatedAt": "%s", "data": { "name": "Hijack" } }
                                  ]
                                }
                                """.formatted(deviceId, sharedGroupId, ts)))
                .andExpect(status().isForbidden());

        // Foreign device -> 403
        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deviceId": "%s",
                                  "operations": [
                                    { "entity": "phrase_groups", "id": "%s", "op": "UPSERT", "clientUpdatedAt": "%s", "data": { "name": "Test" } }
                                  ]
                                }
                                """.formatted(otherDeviceId, UUID.randomUUID(), ts)))
                .andExpect(status().isForbidden());

        // Unknown entity -> 404 SYNC_ENTITY_NOT_FOUND
        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deviceId": "%s",
                                  "operations": [
                                    { "entity": "unknown_table", "id": "%s", "op": "UPSERT", "clientUpdatedAt": "%s", "data": {} }
                                  ]
                                }
                                """.formatted(deviceId, UUID.randomUUID(), ts)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SYNC_ENTITY_NOT_FOUND"));

        // Singleton id != userId -> 400
        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deviceId": "%s",
                                  "operations": [
                                    { "entity": "user_settings", "id": "%s", "op": "UPSERT", "clientUpdatedAt": "%s", "data": {} }
                                  ]
                                }
                                """.formatted(deviceId, UUID.randomUUID(), ts)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // Deleted user with still-valid JWT -> 401
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);
        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deviceId": "%s",
                                  "operations": [
                                    { "entity": "phrase_groups", "id": "%s", "op": "UPSERT", "clientUpdatedAt": "%s", "data": { "name": "AfterDelete" } }
                                  ]
                                }
                                """.formatted(deviceId, UUID.randomUUID(), ts)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("Should reject >256KB payload with 413 and >10 contacts with 422 atomic rollback")
    void shouldEnforceBatchSizeAndLiveCaps() throws Exception {
        String hugePayload = "{\"deviceId\":\"" + deviceId + "\",\"operations\":[{\"padding\":\""
                + "a".repeat(265_000) + "\"}]}";

        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(hugePayload))
                .andExpect(status().isContentTooLarge())
                .andExpect(jsonPath("$.code").value("SYNC_BATCH_TOO_LARGE"));

        // Exceed 10 emergency contacts in a single batch -> 422 + full rollback
        StringBuilder ops = new StringBuilder();
        String ts = Instant.now().toString();
        for (int i = 0; i < 11; i++) {
            if (i > 0) ops.append(',');
            ops.append("""
                    {
                      "entity": "emergency_contacts",
                      "id": "%s",
                      "op": "UPSERT",
                      "clientUpdatedAt": "%s",
                      "data": { "name": "Contact %d", "phone": "+2010000000%02d", "priority": %d }
                    }
                    """.formatted(UUID.randomUUID(), ts, i, i, i));
        }

        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceId\":\"" + deviceId + "\",\"operations\":[" + ops + "]}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("SYNC_LIMIT_EXCEEDED"));

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM emergency_contacts WHERE user_id = ?", Integer.class, userId);
        assertThat(count).isZero();
    }

    @Test
    @DisplayName("Should cascade-delete all synced live and tombstoned rows when user is deleted")
    void shouldCascadeDeleteSyncedRowsOnUserDelete() throws Exception {
        UUID liveGroupId = UUID.randomUUID();
        UUID deletedGroupId = UUID.randomUUID();
        String ts = Instant.now().toString();

        mockMvc.perform(post("/api/v1/sync/upload")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "deviceId": "%s",
                                  "operations": [
                                    { "entity": "phrase_groups", "id": "%s", "op": "UPSERT", "clientUpdatedAt": "%s", "data": { "name": "Live" } },
                                    { "entity": "phrase_groups", "id": "%s", "op": "DELETE", "clientUpdatedAt": "%s" }
                                  ]
                                }
                                """.formatted(deviceId, liveGroupId, ts, deletedGroupId, ts)))
                .andExpect(status().isOk());

        jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);

        Integer remaining = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM phrase_groups WHERE user_id = ?", Integer.class, userId);
        assertThat(remaining).isZero();
    }
}
