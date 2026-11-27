package com.sawt.common.audit;

import com.sawt.common.notification.NotificationPublisher;
import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.OutboxTestSupport;
import com.sawt.common.security.RateLimitFilter;
import com.sawt.common.security.RequestIdFilter;
import com.sawt.user.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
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
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@TestPropertySource(properties = "sawt.audit.trust-forwarded-for=true")
class AuditAndRateLimitTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private RequestIdFilter requestIdFilter;

    @Autowired
    private RateLimitFilter rateLimitFilter;

    @Autowired
    private AuditService auditService;

    @Autowired
    private UserService userService;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OutboxTestSupport outboxTestSupport;

    @MockitoBean
    private NotificationPublisher notificationPublisher;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        outboxTestSupport.clearAll();
        clearInvocations(notificationPublisher);
        rateLimitFilter.clearBuckets();
        this.mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(requestIdFilter)
                .apply(springSecurity())
                .build();
    }

    @Test
    @DisplayName("Should persist security audit events for signup, failed login, verified login, and token reuse without leaking secrets")
    void shouldPersistSecurityAuditEvents() throws Exception {
        String email = "audit-" + UUID.randomUUID() + "@example.com";
        String rawPassword = "MyS3cret-Password!";
        UUID deviceId = UUID.randomUUID();

        // 1. Signup
        mockMvc.perform(post("/api/v1/auth/signup")
                        .header("X-Forwarded-For", "203.0.113.10")
                        .header("User-Agent", "SawtAndroid/1.0")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "firstName": "Omar",
                                  "lastName": "Ahmed",
                                  "email": "%s",
                                  "password": "%s",
                                  "passwordConfirm": "%s"
                                }
                                """.formatted(email, rawPassword, rawPassword)))
                .andExpect(status().isCreated());

        outboxTestSupport.drainOnce();
        ArgumentCaptor<NotificationRequested> eventCaptor = ArgumentCaptor.forClass(NotificationRequested.class);
        verify(notificationPublisher).publish(eventCaptor.capture());
        String verificationToken = eventCaptor.getValue().params().get("token");

        UUID userId = userService.findCredentialsByEmail(email).orElseThrow().userId();

        // 2. Failed login (wrong password) -> 401 INVALID_CREDENTIALS, but audit event must persist!
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("X-Forwarded-For", "203.0.113.10")
                        .header("User-Agent", "SawtAndroid/1.0")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s",
                                  "password": "WrongPassword123!",
                                  "device": {
                                    "deviceId": "%s",
                                    "platform": "android",
                                    "name": "Pixel 8"
                                  }
                                }
                                """.formatted(email, deviceId)))
                .andExpect(status().isUnauthorized());

        // 3. Verify email
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("X-Forwarded-For", "203.0.113.10")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "token": "%s"
                                }
                                """.formatted(verificationToken)))
                .andExpect(status().isOk());

        // 4. Successful login
        MvcResult loginRes = mockMvc.perform(post("/api/v1/auth/login")
                        .header("X-Forwarded-For", "203.0.113.10")
                        .header("User-Agent", "SawtAndroid/1.0")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s",
                                  "password": "%s",
                                  "device": {
                                    "deviceId": "%s",
                                    "platform": "android",
                                    "name": "Pixel 8"
                                  }
                                }
                                """.formatted(email, rawPassword, deviceId)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode loginJson = objectMapper.readTree(loginRes.getResponse().getContentAsString());
        String refresh1 = loginJson.path("data").path("refreshToken").asString();

        // 5. Rotate refresh token
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .header("X-Forwarded-For", "203.0.113.10")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "refreshToken": "%s",
                                  "deviceId": "%s"
                                }
                                """.formatted(refresh1, deviceId)))
                .andExpect(status().isOk());

        // 6. Replay refresh1 -> 401 REFRESH_TOKEN_REUSED, must log TOKEN_REUSE_DETECTED
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .header("X-Forwarded-For", "203.0.113.10")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "refreshToken": "%s",
                                  "deviceId": "%s"
                                }
                                """.formatted(refresh1, deviceId)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("REFRESH_TOKEN_REUSED"));

        List<AuditService.AuditEntryView> events = auditService.findByUserId(userId);
        List<String> eventTypes = events.stream().map(AuditService.AuditEntryView::eventType).toList();

        assertThat(eventTypes).contains(
                AuditEventType.SIGNUP.name(),
                AuditEventType.LOGIN_FAILED.name(),
                AuditEventType.EMAIL_VERIFIED.name(),
                AuditEventType.LOGIN_SUCCESS.name(),
                AuditEventType.TOKEN_ROTATED.name(),
                AuditEventType.TOKEN_REUSE_DETECTED.name()
        );

        // Verify IP & User-Agent captured and secrets never appear in audit logs
        for (AuditService.AuditEntryView entry : events) {
            assertThat(entry.ipAddress()).isEqualTo("203.0.113.10");
            if (entry.metadata() != null) {
                assertThat(entry.metadata().toString()).doesNotContain(rawPassword);
                assertThat(entry.metadata().toString()).doesNotContain(refresh1);
                assertThat(entry.metadata().toString()).doesNotContain(verificationToken);
            }
        }
    }

    @Test
    @DisplayName("RateLimitFilter should return 429 RATE_LIMITED with Retry-After header when bucket capacity is exceeded")
    void rateLimitFilterBlocksExcessiveRequests() throws Exception {
        String testIp = "198.51.100.77";
        String payload = """
                {
                  "email": "ratelimit@example.com"
                }
                """;

        // Consume all 25 tokens in the bucket
        for (int i = 0; i < 25; i++) {
            mockMvc.perform(post("/api/v1/auth/forgot-password")
                            .header("X-Forwarded-For", testIp)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isOk());
        }

        // 26th request from the same IP to the same endpoint -> 429 RATE_LIMITED
        mockMvc.perform(post("/api/v1/auth/forgot-password")
                        .header("X-Forwarded-For", testIp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.requestId").isNotEmpty());

        List<AuditService.AuditEntryView> rateLimitEvents =
                auditService.findByEventType(AuditEventType.RATE_LIMIT_EXCEEDED);
        assertThat(rateLimitEvents)
                .anySatisfy(entry -> {
                    assertThat(entry.ipAddress()).isEqualTo(testIp);
                    assertThat(entry.metadata()).containsEntry("path", "/api/v1/auth/forgot-password");
                });
    }
}
