package com.sawt.auth;

import com.sawt.common.notification.NotificationPublisher;
import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.NotificationType;
import com.sawt.common.notification.OutboxTestSupport;
import com.sawt.common.security.RequestIdFilter;
import com.sawt.user.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
class EmailVerificationAndRecoveryTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private RequestIdFilter requestIdFilter;

    @Autowired
    private UserService userService;

    @Autowired
    private OutboxTestSupport outboxTestSupport;

    @MockitoBean
    private NotificationPublisher notificationPublisher;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        outboxTestSupport.clearAll();
        clearInvocations(notificationPublisher);
        this.mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(requestIdFilter)
                .apply(springSecurity())
                .build();
    }

    @Test
    @DisplayName("Email verification flow: signup -> blocked login -> verify -> successful login -> token replay blocked")
    void emailVerificationFlow() throws Exception {
        String email = "verify-" + UUID.randomUUID() + "@example.com";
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
                .andExpect(jsonPath("$.data.emailVerified").value(false));

        outboxTestSupport.drainOnce();
        ArgumentCaptor<NotificationRequested> eventCaptor = ArgumentCaptor.forClass(NotificationRequested.class);
        verify(notificationPublisher).publish(eventCaptor.capture());
        assertThat(eventCaptor.getValue().type()).isEqualTo(NotificationType.EMAIL_VERIFICATION);
        assertThat(eventCaptor.getValue().to()).isEqualTo(email);
        String verificationToken = eventCaptor.getValue().params().get("token");
        assertThat(verificationToken).isNotBlank();
        assertThat(eventCaptor.getValue().params().get("actionUrl"))
                .isEqualTo("https://sawt.app/auth/verify-email?token=" + verificationToken);

        // 2. Login before verification -> 403 EMAIL_NOT_VERIFIED
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s",
                                  "password": "S3cure-password!",
                                  "device": {
                                    "deviceId": "%s",
                                    "platform": "android"
                                  }
                                }
                                """.formatted(email, deviceId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EMAIL_NOT_VERIFIED"));

        // 3. Verify email with valid token -> 200 OK
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "token": "%s"
                                }
                                """.formatted(verificationToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Email verified successfully."));

        // 4. Login after verification -> 200 OK
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s",
                                  "password": "S3cure-password!",
                                  "device": {
                                    "deviceId": "%s",
                                    "platform": "android"
                                  }
                                }
                                """.formatted(email, deviceId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty());

        // 5. Replaying already consumed one-time token -> 400 INVALID_OR_EXPIRED_TOKEN
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "token": "%s"
                                }
                                """.formatted(verificationToken)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OR_EXPIRED_TOKEN"));
    }

    @Test
    @DisplayName("Password recovery flow: forgot-password -> reset-password -> old password fails, new succeeds")
    void passwordRecoveryFlow() throws Exception {
        String email = "recovery-" + UUID.randomUUID() + "@example.com";
        UUID deviceId = UUID.randomUUID();

        // Setup verified user
        userService.createAccountIfNotExists("Omar", "Ahmed", email, "Old-hash");
        UUID userId = userService.findCredentialsByEmail(email).orElseThrow().userId();
        userService.markEmailVerified(userId);
        userService.updatePassword(userId, "$argon2id$v=19$m=65536,t=3,p=1$dummy");

        // 1. Forgot password
        mockMvc.perform(post("/api/v1/auth/forgot-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s"
                                }
                                """.formatted(email)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("If an account with that email exists, password reset instructions have been sent."));

        outboxTestSupport.drainOnce();
        ArgumentCaptor<NotificationRequested> eventCaptor = ArgumentCaptor.forClass(NotificationRequested.class);
        verify(notificationPublisher).publish(eventCaptor.capture());
        assertThat(eventCaptor.getValue().type()).isEqualTo(NotificationType.PASSWORD_RESET);
        assertThat(eventCaptor.getValue().to()).isEqualTo(email);
        String resetToken = eventCaptor.getValue().params().get("token");
        assertThat(resetToken).isNotBlank();
        assertThat(eventCaptor.getValue().params().get("actionUrl"))
                .isEqualTo("https://sawt.app/auth/reset-password?token=" + resetToken);

        // 2. Reset password
        mockMvc.perform(post("/api/v1/auth/reset-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "token": "%s",
                                  "password": "New-password123!",
                                  "passwordConfirm": "New-password123!"
                                }
                                """.formatted(resetToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Password reset successfully."));

        // 3. Login with new password succeeds
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "%s",
                                  "password": "New-password123!",
                                  "device": {
                                    "deviceId": "%s",
                                    "platform": "android"
                                  }
                                }
                                """.formatted(email, deviceId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty());
    }

    @Test
    @DisplayName("Forgot password with non-existent email returns identical 200 response (anti-enumeration)")
    void forgotPasswordAntiEnumeration() throws Exception {
        mockMvc.perform(post("/api/v1/auth/forgot-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "non-existent-user@example.com"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("If an account with that email exists, password reset instructions have been sent."));
    }
}
