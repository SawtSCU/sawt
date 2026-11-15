package com.sawt.auth;

import com.sawt.common.security.RequestIdFilter;
import com.sawt.user.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
class AuthControllerIntegrationTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private RequestIdFilter requestIdFilter;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserService userService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(requestIdFilter)
                .apply(springSecurity())
                .build();
    }

    @Test
    @DisplayName("Full lifecycle: signup -> login -> rotate refresh -> replay detection -> logout")
    void fullSessionLifecycle() throws Exception {
        String email = "lifecycle-" + UUID.randomUUID() + "@example.com";
        UUID deviceId = UUID.randomUUID();

        // 1. Signup
        mockMvc.perform(post("/api/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "firstName": "Omar",
                                  "lastName": "Ahmed",
                                  "email": "%s",
                                  "password": "S3cure-password!",
                                  "passwordConfirm": "S3cure-password!"
                                }
                                """.formatted(email)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.email").value(email));

        UUID userId = userService.findCredentialsByEmail(email).orElseThrow().userId();
        userService.markEmailVerified(userId);

        // 2. Login
        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s",
                                  "password": "S3cure-password!",
                                  "device": {
                                    "deviceId": "%s",
                                    "platform": "android",
                                    "name": "Pixel 8"
                                  }
                                }
                                """.formatted(email, deviceId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.data.refreshToken").isNotEmpty())
                .andReturn();

        JsonNode loginJson = objectMapper.readTree(loginResult.getResponse().getContentAsString());
        String accessToken = loginJson.at("/data/accessToken").asString();
        String refreshToken1 = loginJson.at("/data/refreshToken").asString();

        // 3. Rotate refresh token (T1 -> T2)
        MvcResult refreshResult = mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "refreshToken": "%s",
                                  "deviceId": "%s"
                                }
                                """.formatted(refreshToken1, deviceId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.data.refreshToken").isNotEmpty())
                .andReturn();

        String refreshToken2 = objectMapper.readTree(refreshResult.getResponse().getContentAsString())
                .at("/data/refreshToken").asString();

        // 4. Replay T1 -> 401 REFRESH_TOKEN_REUSED (and revokes T2!)
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "refreshToken": "%s",
                                  "deviceId": "%s"
                                }
                                """.formatted(refreshToken1, deviceId)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("REFRESH_TOKEN_REUSED"));

        // 5. Attempting to use T2 after family compromise -> 401 REFRESH_TOKEN_REUSED
        mockMvc.perform(post("/api/v1/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "refreshToken": "%s",
                                  "deviceId": "%s"
                                }
                                """.formatted(refreshToken2, deviceId)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("REFRESH_TOKEN_REUSED"));

        // 6. Logout with valid Bearer token
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Authorization", "Bearer " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "refreshToken": "%s",
                                  "allDevices": true
                                }
                                """.formatted(refreshToken2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Logged out."));
    }
}
