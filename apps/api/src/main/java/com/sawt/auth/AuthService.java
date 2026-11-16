package com.sawt.auth;

import com.sawt.auth.dto.AuthSuccessResponse;
import com.sawt.auth.dto.DeviceDto;
import com.sawt.auth.dto.ForgotPasswordRequest;
import com.sawt.auth.dto.LoginRequest;
import com.sawt.auth.dto.LogoutRequest;
import com.sawt.auth.dto.MessageResponse;
import com.sawt.auth.dto.RefreshTokenRequest;
import com.sawt.auth.dto.RefreshTokenResponse;
import com.sawt.auth.dto.ResendVerificationRequest;
import com.sawt.auth.dto.ResetPasswordRequest;
import com.sawt.auth.dto.SignupRequest;
import com.sawt.auth.dto.SignupResponse;
import com.sawt.auth.dto.VerifyEmailRequest;
import com.sawt.common.audit.AuditEventType;
import com.sawt.common.audit.AuditService;
import com.sawt.common.exception.ApiException;
import com.sawt.common.exception.ValidationErrorDetail;
import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.NotificationType;
import com.sawt.common.security.JwtProperties;
import com.sawt.common.security.JwtService;
import com.sawt.user.UserService;
import com.sawt.user.dto.DeviceRegistrationCommand;
import com.sawt.user.dto.UserCredentialsView;
import com.sawt.user.dto.UserSummaryDto;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Orchestrates the authentication slice workflows: account signup, email verification,
 * credential login (Argon2id + email-verified gate), refresh-token rotation, logout,
 * and password recovery with anti-enumeration responses.
 */
@Service
public class AuthService {

    private static final String SIGNUP_MESSAGE =
            "If this email can be registered, a verification email has been sent.";
    private static final String FORGOT_PASSWORD_MESSAGE =
            "If an account with that email exists, password reset instructions have been sent.";

    private final UserService userService;
    private final TokenService tokenService;
    private final OneTimeTokenService oneTimeTokenService;
    private final ApplicationEventPublisher eventPublisher;
    private final AuditService auditService;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final JwtProperties jwtProperties;

    public AuthService(
            UserService userService,
            TokenService tokenService,
            OneTimeTokenService oneTimeTokenService,
            ApplicationEventPublisher eventPublisher,
            AuditService auditService,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            JwtProperties jwtProperties
    ) {
        this.userService = userService;
        this.tokenService = tokenService;
        this.oneTimeTokenService = oneTimeTokenService;
        this.eventPublisher = eventPublisher;
        this.auditService = auditService;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.jwtProperties = jwtProperties;
    }

    /**
     * Registers a new account if the email is unused and sends a 10-minute verification token.
     * Always returns an identical generic response to prevent account enumeration.
     */
    @Transactional
    public SignupResponse signup(SignupRequest request) {
        if (!request.password().equals(request.passwordConfirm())) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED",
                    "One or more fields are invalid.",
                    List.of(new ValidationErrorDetail(
                            "passwordConfirm",
                            "PASSWORDS_DO_NOT_MATCH",
                            "Passwords do not match."
                    ))
            );
        }

        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        String passwordHash = passwordEncoder.encode(request.password());

        Optional<UUID> createdUserId = userService.createAccountIfNotExists(
                request.firstName(),
                request.lastName(),
                normalizedEmail,
                passwordHash
        );

        createdUserId.ifPresent(userId -> {
            String rawToken = oneTimeTokenService.issueToken(userId, OneTimeToken.TYPE_EMAIL_VERIFICATION);
            eventPublisher.publishEvent(NotificationRequested.of(
                    NotificationType.EMAIL_VERIFICATION,
                    normalizedEmail,
                    "ar",
                    Map.of("token", rawToken)
            ));
            auditService.log(AuditEventType.SIGNUP, userId);
        });

        return new SignupResponse(
                new SignupResponse.SignupData(normalizedEmail, false),
                SIGNUP_MESSAGE
        );
    }

    /**
     * Verifies a user's email address by consuming a valid {@code EMAIL_VERIFICATION} token.
     */
    @Transactional
    public MessageResponse verifyEmail(VerifyEmailRequest request) {
        UUID userId = oneTimeTokenService.consumeToken(request.token(), OneTimeToken.TYPE_EMAIL_VERIFICATION);
        userService.markEmailVerified(userId);
        auditService.log(AuditEventType.EMAIL_VERIFIED, userId);
        return new MessageResponse("Email verified successfully.");
    }

    /**
     * Re-issues an email verification token if the account exists and is still unverified,
     * returning a generic anti-enumeration response in all cases.
     */
    @Transactional
    public MessageResponse resendVerification(ResendVerificationRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        userService.findCredentialsByEmail(normalizedEmail).ifPresent(creds -> {
            if (!creds.emailVerified()) {
                String rawToken = oneTimeTokenService.issueToken(creds.userId(), OneTimeToken.TYPE_EMAIL_VERIFICATION);
                eventPublisher.publishEvent(NotificationRequested.of(
                        NotificationType.EMAIL_VERIFICATION,
                        normalizedEmail,
                        "ar",
                        Map.of("token", rawToken)
                ));
            }
        });
        return new MessageResponse(SIGNUP_MESSAGE);
    }

    /**
     * Authenticates a verified user via Argon2id, registers/updates their device record,
     * and issues an access JWT plus a new refresh-token family.
     * Uses {@code noRollbackFor = ApiException.class} so failed login audit logs commit.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public AuthSuccessResponse login(LoginRequest request) {
        UserCredentialsView credentials = userService.findCredentialsByEmail(request.email())
                .orElseThrow(() -> {
                    auditService.logIndependent(AuditEventType.LOGIN_FAILED, null, Map.of("reason", "USER_NOT_FOUND"));
                    return invalidCredentials();
                });

        if (credentials.passwordHash() == null
                || !passwordEncoder.matches(request.password(), credentials.passwordHash())) {
            auditService.logIndependent(AuditEventType.LOGIN_FAILED, credentials.userId(), Map.of("reason", "BAD_PASSWORD"));
            throw invalidCredentials();
        }

        if (!credentials.emailVerified()) {
            auditService.logIndependent(AuditEventType.LOGIN_FAILED, credentials.userId(), Map.of("reason", "EMAIL_NOT_VERIFIED"));
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "EMAIL_NOT_VERIFIED",
                    "Email verification is required before logging in."
            );
        }

        DeviceDto deviceDto = request.device();
        UUID internalDeviceId = userService.registerOrUpdateDevice(
                credentials.userId(),
                new DeviceRegistrationCommand(
                        deviceDto.deviceId(),
                        deviceDto.platform(),
                        deviceDto.name(),
                        deviceDto.pushToken()
                )
        );

        String accessToken = jwtService.issueAccessToken(credentials.userId());
        TokenService.IssuedRefreshToken issuedRefresh =
                tokenService.issueNewFamily(credentials.userId(), internalDeviceId);
        UserSummaryDto userSummary = userService.getUserSummary(credentials.userId());

        auditService.log(
                AuditEventType.LOGIN_SUCCESS,
                credentials.userId(),
                Map.of("deviceId", deviceDto.deviceId().toString())
        );

        return new AuthSuccessResponse(
                new AuthSuccessResponse.AuthData(
                        accessToken,
                        jwtProperties.accessTokenTtlSeconds(),
                        issuedRefresh.rawToken(),
                        issuedRefresh.expiresInSeconds(),
                        userSummary
                ),
                null
        );
    }

    /**
     * Rotates the presented refresh token and mints a fresh short-lived access JWT.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public RefreshTokenResponse refresh(RefreshTokenRequest request) {
        TokenService.IssuedRefreshToken rotated =
                tokenService.rotate(request.refreshToken(), request.deviceId());
        String newAccessToken = jwtService.issueAccessToken(rotated.userId());

        return new RefreshTokenResponse(
                new RefreshTokenResponse.RefreshData(
                        newAccessToken,
                        jwtProperties.accessTokenTtlSeconds(),
                        rotated.rawToken(),
                        rotated.expiresInSeconds()
                )
        );
    }

    /**
     * Revokes the current session's refresh token or all device sessions for the user.
     */
    @Transactional
    public MessageResponse logout(UUID authenticatedUserId, LogoutRequest request) {
        tokenService.revokeOnLogout(
                authenticatedUserId,
                request.refreshToken(),
                request.isAllDevices()
        );
        auditService.log(
                AuditEventType.LOGOUT,
                authenticatedUserId,
                Map.of("allDevices", request.isAllDevices())
        );
        return new MessageResponse("Logged out.");
    }

    /**
     * Dispatches a 10-minute password-reset token if the email exists, returning a generic
     * anti-enumeration response regardless of whether an account was found.
     */
    @Transactional
    public MessageResponse forgotPassword(ForgotPasswordRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        userService.findCredentialsByEmail(normalizedEmail).ifPresent(creds -> {
            String rawToken = oneTimeTokenService.issueToken(creds.userId(), OneTimeToken.TYPE_PASSWORD_RESET);
            eventPublisher.publishEvent(NotificationRequested.of(
                    NotificationType.PASSWORD_RESET,
                    normalizedEmail,
                    "ar",
                    Map.of("token", rawToken)
            ));
            auditService.log(AuditEventType.PASSWORD_RESET_REQUESTED, creds.userId());
        });
        return new MessageResponse(FORGOT_PASSWORD_MESSAGE);
    }

    /**
     * Consumes a {@code PASSWORD_RESET} token, updates the Argon2id password hash,
     * and revokes all active refresh-token sessions for the user.
     */
    @Transactional
    public MessageResponse resetPassword(ResetPasswordRequest request) {
        if (!request.password().equals(request.passwordConfirm())) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED",
                    "One or more fields are invalid.",
                    List.of(new ValidationErrorDetail(
                            "passwordConfirm",
                            "PASSWORDS_DO_NOT_MATCH",
                            "Passwords do not match."
                    ))
            );
        }

        UUID userId = oneTimeTokenService.consumeToken(request.token(), OneTimeToken.TYPE_PASSWORD_RESET);
        String newPasswordHash = passwordEncoder.encode(request.password());
        userService.updatePassword(userId, newPasswordHash);

        // Security best practice: revoke all sessions on password reset
        tokenService.revokeOnLogout(userId, null, true);
        auditService.log(AuditEventType.PASSWORD_RESET_COMPLETED, userId);

        return new MessageResponse("Password reset successfully.");
    }

    private static ApiException invalidCredentials() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "INVALID_CREDENTIALS",
                "Invalid email or password."
        );
    }
}
