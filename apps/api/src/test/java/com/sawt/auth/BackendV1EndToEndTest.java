package com.sawt.auth;

import com.sawt.common.notification.NotificationPublisher;
import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.OutboxTestSupport;
import com.sawt.common.security.RateLimitFilter;
import com.sawt.common.security.RequestIdFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
class BackendV1EndToEndTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private RequestIdFilter requestIdFilter;

    @Autowired
    private RateLimitFilter rateLimitFilter;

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
    @DisplayName("Full Backend V1 E2E: signup -> verify email -> login -> profile/language -> all 4 setup steps -> second session login -> rotate & revoke refresh tokens")
    void fullBackendV1EndToEndJourney() throws Exception {
        String email = "e2e-" + UUID.randomUUID() + "@example.com";
        String password = "S3cure-E2E-Password!";
        UUID device1Id = UUID.randomUUID();
        UUID device2Id = UUID.randomUUID();

        // 1. Signup
        mockMvc.perform(post("/api/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "firstName": "Omar",
                                  "lastName": "Ahmed",
                                  "email": "%s",
                                  "password": "%s",
                                  "passwordConfirm": "%s"
                                }
                                """.formatted(email, password, password)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.emailVerified").value(false));

        outboxTestSupport.drainOnce();
        ArgumentCaptor<NotificationRequested> eventCaptor = ArgumentCaptor.forClass(NotificationRequested.class);
        verify(notificationPublisher).publish(eventCaptor.capture());
        String verifyToken = eventCaptor.getValue().params().get("token");

        // 2. Verify email
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "token": "%s"
                                }
                                """.formatted(verifyToken)))
                .andExpect(status().isOk());

        // 3. Login on Device 1
        MvcResult login1Result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s",
                                  "password": "%s",
                                  "device": {
                                    "deviceId": "%s",
                                    "platform": "android",
                                    "name": "Pixel 8 Pro"
                                  }
                                }
                                """.formatted(email, password, device1Id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.setupStatus").value("CONNECTION"))
                .andReturn();

        JsonNode login1Json = objectMapper.readTree(login1Result.getResponse().getContentAsString());
        String accessToken1 = login1Json.path("data").path("accessToken").asString();
        String refreshToken1 = login1Json.path("data").path("refreshToken").asString();

        // 4. Update personal profile (PATCH /api/v1/me) & onboarding language preferences
        mockMvc.perform(patch("/api/v1/me")
                        .header("Authorization", "Bearer " + accessToken1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "firstName": "Omar",
                                  "lastName": "El-Sayed"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lastName").value("El-Sayed"));

        mockMvc.perform(patch("/api/v1/users/me/onboarding-profile")
                        .header("Authorization", "Bearer " + accessToken1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "arabicAudioLanguage": "ar-EG",
                                  "signLanguageDialect": "egyptian",
                                  "interfaceLanguage": "ar"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.signLanguageDialect").value("egyptian"));

        // 5. Complete all 4 setup steps in strict order
        List<String> orderedSteps = List.of(
                "CONNECTION",
                "CALIBRATION",
                "EMERGENCY_SETUP",
                "PHONE_COMPATIBILITY"
        );
        List<String> expectedNextStep = List.of(
                "CALIBRATION",
                "EMERGENCY_SETUP",
                "PHONE_COMPATIBILITY",
                "COMPLETED"
        );
        for (int i = 0; i < orderedSteps.size(); i++) {
            String step = orderedSteps.get(i);
            String nextStep = expectedNextStep.get(i);

            mockMvc.perform(patch("/api/v1/users/me/setup-status")
                            .header("Authorization", "Bearer " + accessToken1)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "step": "%s"
                                    }
                                    """.formatted(step)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.currentStep").value(nextStep));
        }

        // Verify GET /api/v1/me reflects completed setup
        mockMvc.perform(get("/api/v1/me")
                        .header("Authorization", "Bearer " + accessToken1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.setupStatus").value("COMPLETED"));

        // 6. Login on a second session (Device 2)
        MvcResult login2Result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s",
                                  "password": "%s",
                                  "device": {
                                    "deviceId": "%s",
                                    "platform": "android",
                                    "name": "Galaxy S24"
                                  }
                                }
                                """.formatted(email, password, device2Id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.user.setupStatus").value("COMPLETED"))
                .andReturn();

        JsonNode login2Json = objectMapper.readTree(login2Result.getResponse().getContentAsString());
        String refreshToken2 = login2Json.path("data").path("refreshToken").asString();

        // 7. Rotate refresh token on Device 1
        MvcResult rotateResult = mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "refreshToken": "%s",
                                  "deviceId": "%s"
                                }
                                """.formatted(refreshToken1, device1Id)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode rotateJson = objectMapper.readTree(rotateResult.getResponse().getContentAsString());
        String rotatedRefreshToken1 = rotateJson.path("data").path("refreshToken").asString();

        // 8. Logout current session on Device 1 -> revokes rotatedRefreshToken1, while Device 2 remains active
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Authorization", "Bearer " + accessToken1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "refreshToken": "%s",
                                  "allDevices": false
                                }
                                """.formatted(rotatedRefreshToken1)))
                .andExpect(status().isOk());

        // Device 1 refresh token is now revoked
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "refreshToken": "%s",
                                  "deviceId": "%s"
                                }
                                """.formatted(rotatedRefreshToken1, device1Id)))
                .andExpect(status().isUnauthorized());

        // Device 2 refresh token still works independently
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "refreshToken": "%s",
                                  "deviceId": "%s"
                                }
                                """.formatted(refreshToken2, device2Id)))
                .andExpect(status().isOk());
    }
}
