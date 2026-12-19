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
    @DisplayName("GET /api/v1/me returns user profile")
    void getMeReturnsProfile() throws Exception {
        mockMvc.perform(get("/api/v1/me")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(userId.toString()))
                .andExpect(jsonPath("$.data.firstName").value("Omar"))
                .andExpect(jsonPath("$.data.lastName").value("Ahmed"));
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
}
