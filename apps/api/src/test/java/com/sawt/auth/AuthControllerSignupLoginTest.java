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
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@Transactional
class AuthControllerSignupLoginTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private RequestIdFilter requestIdFilter;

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
    @DisplayName("POST /api/v1/auth/signup creates user and returns 201 Created")
    void signupCreatesUserAndReturns201() throws Exception {
        String body = """
                {
                  "firstName": "Omar",
                  "lastName": "Ahmed",
                  "email": "omar@example.com",
                  "password": "S3cure-password!",
                  "passwordConfirm": "S3cure-password!"
                }
                """;

        mockMvc.perform(post("/api/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.email").value("omar@example.com"))
                .andExpect(jsonPath("$.data.emailVerified").value(false))
                .andExpect(jsonPath("$.message").value("If this email can be registered, a verification email has been sent."));
    }

    @Test
    @DisplayName("POST /api/v1/auth/signup returns identical 201 for duplicate email (anti-enumeration)")
    void duplicateEmailReturnsIdentical201() throws Exception {
        String body = """
                {
                  "firstName": "Omar",
                  "lastName": "Ahmed",
                  "email": "existing@example.com",
                  "password": "S3cure-password!",
                  "passwordConfirm": "S3cure-password!"
                }
                """;

        mockMvc.perform(post("/api/v1/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.email").value("existing@example.com"))
                .andExpect(jsonPath("$.data.emailVerified").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/auth/signup with mismatched passwordConfirm returns 400 PASSWORDS_DO_NOT_MATCH")
    void signupPasswordMismatchReturns400() throws Exception {
        String body = """
                {
                  "firstName": "Omar",
                  "lastName": "Ahmed",
                  "email": "mismatch@example.com",
                  "password": "S3cure-password!",
                  "passwordConfirm": "Different-password!"
                }
                """;

        mockMvc.perform(post("/api/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.details[0].field").value("passwordConfirm"))
                .andExpect(jsonPath("$.details[0].code").value("PASSWORDS_DO_NOT_MATCH"));
    }

    @Test
    @DisplayName("POST /api/v1/auth/login with valid credentials returns 200 with JWT and UserSummaryDto")
    void loginWithValidCredentialsReturns200() throws Exception {
        String signupBody = """
                {
                  "firstName": "Omar",
                  "lastName": "Ahmed",
                  "email": "login@example.com",
                  "password": "S3cure-password!",
                  "passwordConfirm": "S3cure-password!"
                }
                """;
        mockMvc.perform(post("/api/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupBody))
                .andExpect(status().isCreated());

        UUID userId = userService.findCredentialsByEmail("login@example.com").orElseThrow().userId();
        userService.markEmailVerified(userId);

        String loginBody = """
                {
                  "email": "login@example.com",
                  "password": "S3cure-password!",
                  "device": {
                    "deviceId": "%s",
                    "platform": "android",
                    "name": "Pixel 8"
                  }
                }
                """.formatted(UUID.randomUUID());

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.data.accessTokenExpiresIn").value(900))
                .andExpect(jsonPath("$.data.user.email").value("login@example.com"))
                .andExpect(jsonPath("$.data.user.firstName").value("Omar"))
                .andExpect(jsonPath("$.data.user.setupStatus").value("CONNECTION"));
    }

    @Test
    @DisplayName("POST /api/v1/auth/login with wrong password returns 401 INVALID_CREDENTIALS")
    void loginWithWrongPasswordReturns401() throws Exception {
        String signupBody = """
                {
                  "firstName": "Omar",
                  "lastName": "Ahmed",
                  "email": "wrongpass@example.com",
                  "password": "S3cure-password!",
                  "passwordConfirm": "S3cure-password!"
                }
                """;
        mockMvc.perform(post("/api/v1/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupBody))
                .andExpect(status().isCreated());

        UUID userId = userService.findCredentialsByEmail("wrongpass@example.com").orElseThrow().userId();
        userService.markEmailVerified(userId);

        String loginBody = """
                {
                  "email": "wrongpass@example.com",
                  "password": "Wrong-password!",
                  "device": {
                    "deviceId": "%s",
                    "platform": "android"
                  }
                }
                """.formatted(UUID.randomUUID());

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }
}
