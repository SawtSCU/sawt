package com.sawt.auth;

import com.sawt.auth.dto.AuthSuccessResponse;
import com.sawt.auth.dto.DeviceDto;
import com.sawt.auth.dto.ForgotPasswordRequest;
import com.sawt.auth.dto.GoogleAuthRequest;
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
import com.sawt.common.audit.AuditContext;
import com.sawt.common.audit.AuditEventType;
import com.sawt.common.audit.Audited;
import com.sawt.common.exception.ApiException;
import com.sawt.common.exception.ValidationErrorDetail;
import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.NotificationType;
import com.sawt.common.security.JwtProperties;
import com.sawt.common.security.JwtService;
import com.sawt.user.UserService;
import com.sawt.user.dto.DeviceRegistrationCommand;
import com.sawt.user.dto.GoogleUserProvisionCommand;
import com.sawt.user.dto.GoogleUserProvisionResult;
import com.sawt.user.dto.UserAccountSnapshot;
import com.sawt.user.dto.UserSummaryDto;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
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
 * Orchestrates the authentication slice workflows: account signup, email
 * verification,
 * credential login (Argon2id + email-verified gate), refresh-token rotation,
 * logout,
 * and password recovery with anti-enumeration responses.
 */
@Service
@EnableConfigurationProperties(AuthLinkProperties.class)
@RequiredArgsConstructor
public class AuthService {

    private static final String SIGNUP_MESSAGE = "If this email can be registered, a verification email has been sent.";
    private static final String FORGOT_PASSWORD_MESSAGE = "If an account with that email exists, password reset instructions have been sent.";

    private final UserService userService;
    private final TokenService tokenService;
    private final OneTimeTokenService oneTimeTokenService;
    private final ApplicationEventPublisher eventPublisher;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final JwtProperties jwtProperties;
    private final GoogleIdTokenVerifier googleIdTokenVerifier;
    private final AuthLinkProperties authLinkProperties;

    /**
     * Registers a new account if the email is unused and sends a 10-minute
     * verification token.
     * Always returns an identical generic response to prevent account enumeration.
     */
    @Transactional
    @Audited(value = AuditEventType.SIGNUP, conditional = true)
    public SignupResponse signup(SignupRequest request) {
        validatePasswordsMatch(request.password(), request.passwordConfirm());

        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        String passwordHash = passwordEncoder.encode(request.password());

        Optional<UUID> createdUserId = userService.createAccountIfNotExists(
                request.firstName(),
                request.lastName(),
                normalizedEmail,
                passwordHash);

        createdUserId.ifPresent(userId -> {
            issueAndSendOneTimeToken(
                    userId,
                    normalizedEmail,
                    OneTimeToken.TYPE_EMAIL_VERIFICATION,
                    NotificationType.EMAIL_VERIFICATION);
            AuditContext.userId(userId);
            AuditContext.markRecorded();
        });

        return new SignupResponse(
                new SignupResponse.SignupData(normalizedEmail, false),
                SIGNUP_MESSAGE);
    }

    /**
     * Verifies a user's email address by consuming a valid
     * {@code EMAIL_VERIFICATION} token.
     */
    @Transactional
    @Audited(AuditEventType.EMAIL_VERIFIED)
    public MessageResponse verifyEmail(VerifyEmailRequest request) {
        UUID userId = oneTimeTokenService.consumeToken(request.token(), OneTimeToken.TYPE_EMAIL_VERIFICATION);
        userService.markEmailVerified(userId);
        AuditContext.userId(userId);
        return new MessageResponse("Email verified successfully.");
    }

    /**
     * Re-issues an email verification token if the account exists and is still
     * unverified,
     * returning a generic anti-enumeration response in all cases.
     */
    @Transactional
    public MessageResponse resendVerification(ResendVerificationRequest request) {
        userService.findAccountSnapshotByEmail(request.email()).ifPresent(account -> {
            if (!account.emailVerified() && !account.isPendingDeletion()) {
                issueAndSendOneTimeToken(
                        account.userId(),
                        account.email(),
                        OneTimeToken.TYPE_EMAIL_VERIFICATION,
                        NotificationType.EMAIL_VERIFICATION);
            }
        });
        return new MessageResponse(SIGNUP_MESSAGE);
    }

    /**
     * Authenticates a verified user via Argon2id, registers/updates their device
     * record,
     * and issues an access JWT plus a new refresh-token family.
     */
    @Transactional
    @Audited(value = AuditEventType.LOGIN_SUCCESS, onFailure = AuditEventType.LOGIN_FAILED, metadata = "deviceId=#request.device().deviceId().toString()")
    public AuthSuccessResponse login(LoginRequest request) {
        UserAccountSnapshot account = userService.findAccountSnapshotByEmail(request.email())
                .orElseThrow(() -> {
                    AuditContext.meta("reason", "USER_NOT_FOUND");
                    return invalidCredentials();
                });

        if (account.passwordHash() == null
                || !passwordEncoder.matches(request.password(), account.passwordHash())) {
            AuditContext.userId(account.userId());
            AuditContext.meta("reason", "BAD_PASSWORD");
            throw invalidCredentials();
        }

        if (account.isPendingDeletion()) {
            AuditContext.userId(account.userId());
            AuditContext.meta("reason", "ACCOUNT_PENDING_DELETION");
            throw pendingDeletionException(account);
        }

        if (!account.emailVerified()) {
            AuditContext.userId(account.userId());
            AuditContext.meta("reason", "EMAIL_NOT_VERIFIED");
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "EMAIL_NOT_VERIFIED",
                    "Email verification is required before logging in.");
        }

        AuditContext.userId(account.userId());

        return issueSession(account.userId(), request.device());
    }

    /**
     * Verifies a mobile-issued Google OIDC ID token, resolves or provisions the
     * user account
     * (with pre-hijacking protection on unverified email collisions), registers the
     * device,
     * and issues a Sawt access JWT and rotating refresh-token family.
     */
    @Transactional
    @Audited(value = AuditEventType.LOGIN_SUCCESS, onFailure = AuditEventType.LOGIN_FAILED, metadata = "provider='google',deviceId=#request.device().deviceId().toString()")
    public AuthSuccessResponse loginWithGoogle(GoogleAuthRequest request) {
        AuditContext.meta("provider", "google");
        GoogleUserClaims claims = googleIdTokenVerifier.verify(request.idToken());
        String[] resolvedNames = resolveNameParts(claims);

        GoogleUserProvisionResult provisionResult = userService.findOrProvisionGoogleUser(
                new GoogleUserProvisionCommand(
                        claims.sub(),
                        claims.email(),
                        resolvedNames[0],
                        resolvedNames[1],
                        claims.pictureUrl()));

        userService.getAccountSnapshot(provisionResult.userId())
                .filter(UserAccountSnapshot::isPendingDeletion)
                .ifPresent(account -> {
                    AuditContext.userId(account.userId());
                    AuditContext.meta("reason", "ACCOUNT_PENDING_DELETION");
                    throw pendingDeletionException(account);
                });

        if (provisionResult.clearedUnverifiedPassword()) {
            oneTimeTokenService.invalidateActiveTokens(
                    provisionResult.userId(),
                    OneTimeToken.TYPE_EMAIL_VERIFICATION);
        }

        AuditContext.userId(provisionResult.userId());
        AuditContext.meta("newlyCreated", provisionResult.newlyCreated());
        AuditContext.meta("linkedExisting", provisionResult.linkedExisting());

        return issueSession(provisionResult.userId(), request.device());
    }

    /**
     * Rotates the presented refresh token and mints a fresh short-lived access JWT.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public RefreshTokenResponse refresh(RefreshTokenRequest request) {
        TokenService.IssuedRefreshToken rotated = tokenService.rotate(request.refreshToken(), request.deviceId());
        String newAccessToken = jwtService.issueAccessToken(rotated.userId());

        return new RefreshTokenResponse(
                new RefreshTokenResponse.RefreshData(
                        newAccessToken,
                        jwtProperties.accessTokenTtlSeconds(),
                        rotated.rawToken(),
                        rotated.expiresInSeconds()));
    }

    /**
     * Revokes the current session's refresh token or all device sessions for the
     * user.
     */
    @Transactional
    @Audited(value = AuditEventType.LOGOUT, userId = "#authenticatedUserId", metadata = "allDevices=#request.isAllDevices()")
    public MessageResponse logout(UUID authenticatedUserId, LogoutRequest request) {
        tokenService.revokeOnLogout(
                authenticatedUserId,
                request.refreshToken(),
                request.isAllDevices());
        return new MessageResponse("Logged out.");
    }

    /**
     * Dispatches a 10-minute password-reset token if the email exists, returning a
     * generic
     * anti-enumeration response regardless of whether an account was found.
     */
    @Transactional
    @Audited(value = AuditEventType.PASSWORD_RESET_REQUESTED, conditional = true)
    public MessageResponse forgotPassword(ForgotPasswordRequest request) {
        userService.findAccountSnapshotByEmail(request.email()).ifPresent(account -> {
            // Google-only or pending-deletion accounts should not receive password-reset
            // tokens
            if (account.passwordHash() == null || account.isPendingDeletion()) {
                return;
            }
            issueAndSendOneTimeToken(
                    account.userId(),
                    account.email(),
                    OneTimeToken.TYPE_PASSWORD_RESET,
                    NotificationType.PASSWORD_RESET);
            AuditContext.userId(account.userId());
            AuditContext.markRecorded();
        });
        return new MessageResponse(FORGOT_PASSWORD_MESSAGE);
    }

    /**
     * Consumes a {@code PASSWORD_RESET} token, updates the Argon2id password hash,
     * and revokes all active refresh-token sessions for the user.
     */
    @Transactional
    @Audited(AuditEventType.PASSWORD_RESET_COMPLETED)
    public MessageResponse resetPassword(ResetPasswordRequest request) {
        validatePasswordsMatch(request.password(), request.passwordConfirm());

        UUID userId = oneTimeTokenService.consumeToken(request.token(), OneTimeToken.TYPE_PASSWORD_RESET);
        String newPasswordHash = passwordEncoder.encode(request.password());
        userService.updatePassword(userId, newPasswordHash);

        // Security best practice: revoke all sessions on password reset
        tokenService.revokeOnLogout(userId, null, true);
        AuditContext.userId(userId);

        return new MessageResponse("Password reset successfully.");
    }

    private AuthSuccessResponse issueSession(UUID userId, DeviceDto deviceDto) {
        UUID internalDeviceId = userService.registerOrUpdateDevice(
                userId,
                new DeviceRegistrationCommand(
                        deviceDto.deviceId(),
                        deviceDto.platform(),
                        deviceDto.name(),
                        deviceDto.pushToken()));

        String accessToken = jwtService.issueAccessToken(userId);
        TokenService.IssuedRefreshToken issuedRefresh = tokenService.issueNewFamily(userId, internalDeviceId);
        UserSummaryDto userSummary = userService.getUserSummary(userId);

        return new AuthSuccessResponse(
                new AuthSuccessResponse.AuthData(
                        accessToken,
                        jwtProperties.accessTokenTtlSeconds(),
                        issuedRefresh.rawToken(),
                        issuedRefresh.expiresInSeconds(),
                        userSummary));
    }

    private void issueAndSendOneTimeToken(
            UUID userId,
            String email,
            String tokenType,
            NotificationType notificationType) {
        String rawToken = oneTimeTokenService.issueToken(userId, tokenType);
        String actionPath = switch (notificationType) {
            case EMAIL_VERIFICATION -> AuthLinkProperties.VERIFY_EMAIL_PATH;
            case PASSWORD_RESET -> AuthLinkProperties.RESET_PASSWORD_PATH;
            default ->
                throw new IllegalArgumentException("Unsupported one-time token notification type: " + notificationType);
        };
        String actionUrl = authLinkProperties.buildActionUrl(actionPath, rawToken);
        eventPublisher.publishEvent(NotificationRequested.forUser(
                userId,
                notificationType,
                email,
                "ar",
                Map.of("token", rawToken, "actionUrl", actionUrl)));
    }

    private static void validatePasswordsMatch(String password, String passwordConfirm) {
        if (!password.equals(passwordConfirm)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED",
                    "One or more fields are invalid.",
                    List.of(new ValidationErrorDetail(
                            "passwordConfirm",
                            "PASSWORDS_DO_NOT_MATCH",
                            "Passwords do not match.")));
        }
    }

    private static String[] resolveNameParts(GoogleUserClaims claims) {
        String given = claims.givenName();
        String family = claims.familyName();
        if ((given == null || given.isBlank()) && claims.fullName() != null && !claims.fullName().isBlank()) {
            String[] parts = claims.fullName().trim().split("\\s+", 2);
            given = parts[0];
            if ((family == null || family.isBlank()) && parts.length > 1) {
                family = parts[1];
            }
        }
        return new String[] { given, family };
    }

    private static ApiException invalidCredentials() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "INVALID_CREDENTIALS",
                "Invalid email or password.");
    }

    private static ApiException pendingDeletionException(UserAccountSnapshot account) {
        return new ApiException(
                HttpStatus.FORBIDDEN,
                "ACCOUNT_PENDING_DELETION",
                "This account is scheduled for deletion. Sign in again to confirm cancellation.",
                Map.of("deleteAfter", account.deleteAfter().toString()));
    }
}
