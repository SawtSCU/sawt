package com.sawt.user;

import com.sawt.common.security.JwtService;
import com.sawt.common.security.RequestIdFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@Transactional
class UserControllerIntegrationTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private RequestIdFilter requestIdFilter;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private UserService userService;

    private MockMvc mockMvc;
    private UUID userId;
    private String token;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(requestIdFilter)
                .apply(springSecurity())
                .build();

        String email = "test-user-" + UUID.randomUUID() + "@example.com";
        userService.createAccountIfNotExists("Omar", "Ahmed", email, "passwordHash");
        this.userId = userService.findCredentialsByEmail(email).orElseThrow().userId();
        this.token = jwtService.issueAccessToken(userId);
    }

    @Test
    @DisplayName("GET /api/v1/me returns user profile and initial CONNECTION setup step")
    void getMeReturnsProfile() throws Exception {
        mockMvc.perform(get("/api/v1/me")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(userId.toString()))
                .andExpect(jsonPath("$.data.firstName").value("Omar"))
                .andExpect(jsonPath("$.data.lastName").value("Ahmed"))
                .andExpect(jsonPath("$.data.setupStatus").value("CONNECTION"));
    }

    @Test
    @DisplayName("PATCH /api/v1/me updates first and last name")
    void patchMeUpdatesName() throws Exception {
        mockMvc.perform(patch("/api/v1/me")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "firstName": "OmarUpdated",
                                  "lastName": "AhmedUpdated"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.firstName").value("OmarUpdated"))
                .andExpect(jsonPath("$.data.lastName").value("AhmedUpdated"));
    }

    @Test
    @DisplayName("PATCH /api/v1/users/me/onboarding-profile updates language and dialect preferences")
    void patchOnboardingProfileUpdatesLanguages() throws Exception {
        mockMvc.perform(patch("/api/v1/users/me/onboarding-profile")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "arabicAudioLanguage": "ar-EG",
                                  "signLanguageDialect": "egyptian",
                                  "interfaceLanguage": "ar"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.arabicAudioLanguage").value("ar-EG"))
                .andExpect(jsonPath("$.data.signLanguageDialect").value("egyptian"))
                .andExpect(jsonPath("$.data.interfaceLanguage").value("ar"));
    }

    @Test
    @DisplayName("State machine strictly enforces 4-step sequential setup and rejects skipping")
    void stateMachineEnforcesSequentialOrder() throws Exception {
        // Attempting to skip ahead from CONNECTION directly to EMERGENCY_SETUP -> 400 INVALID_SETUP_STEP
        mockMvc.perform(patch("/api/v1/users/me/setup-status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "step": "EMERGENCY_SETUP"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_SETUP_STEP"));

        // Step 1: Complete CONNECTION -> currentStep advances to CALIBRATION
        mockMvc.perform(patch("/api/v1/users/me/setup-status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "step": "CONNECTION"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("CALIBRATION"))
                .andExpect(jsonPath("$.data.connectionCompletedAt").isNotEmpty());

        // Step 2: Complete CALIBRATION -> currentStep advances to EMERGENCY_SETUP
        mockMvc.perform(patch("/api/v1/users/me/setup-status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "step": "CALIBRATION"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("EMERGENCY_SETUP"))
                .andExpect(jsonPath("$.data.calibrationCompletedAt").isNotEmpty());

        // Re-executing an earlier step (CONNECTION) is idempotent -> remains at EMERGENCY_SETUP
        mockMvc.perform(patch("/api/v1/users/me/setup-status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "step": "CONNECTION"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("EMERGENCY_SETUP"));

        // Step 3: Complete EMERGENCY_SETUP -> currentStep advances to PHONE_COMPATIBILITY
        mockMvc.perform(patch("/api/v1/users/me/setup-status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "step": "EMERGENCY_SETUP"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("PHONE_COMPATIBILITY"))
                .andExpect(jsonPath("$.data.emergencySetupCompletedAt").isNotEmpty());

        // Step 4: Complete PHONE_COMPATIBILITY -> currentStep advances to COMPLETED
        mockMvc.perform(patch("/api/v1/users/me/setup-status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "step": "PHONE_COMPATIBILITY"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentStep").value("COMPLETED"))
                .andExpect(jsonPath("$.data.phoneCompatibilityCompletedAt").isNotEmpty());
    }
}
