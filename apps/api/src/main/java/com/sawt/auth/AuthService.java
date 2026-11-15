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
import com.sawt.common.exception.ApiException;
import com.sawt.common.exception.ValidationErrorDetail;
import com.sawt.common.mail.EmailService;
import com.sawt.common.security.JwtProperties;
import com.sawt.common.security.JwtService;
import com.sawt.user.UserService;
import com.sawt.user.dto.DeviceRegistrationCommand;
import com.sawt.user.dto.UserCredentialsView;
import com.sawt.user.dto.UserSummaryDto;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Service
public class AuthService {

    private static final String SIGNUP_MESSAGE =
            "If this email can be registered, a verification email has been sent.";
    private static final String FORGOT_PASSWORD_MESSAGE =
            "If an account with that email exists, password reset instructions have been sent.";

    private final UserService userService;
    private final TokenService tokenService;
    private final OneTimeTokenService oneTimeTokenService;
    private final EmailService emailService;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final JwtProperties jwtProperties;

    public AuthService(
            UserService userService,
            TokenService tokenService,
            OneTimeTokenService oneTimeTokenService,
            EmailService emailService,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            JwtProperties jwtProperties
    ) {
        this.userService = userService;
        this.tokenService = tokenService;
        this.oneTimeTokenService = oneTimeTokenService;
        this.emailService = emailService;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.jwtProperties = jwtProperties;
    }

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
            emailService.sendVerificationEmail(normalizedEmail, rawToken);
        });

        return new SignupResponse(
                new SignupResponse.SignupData(normalizedEmail, false),
                SIGNUP_MESSAGE
        );
    }

    @Transactional
    public MessageResponse verifyEmail(VerifyEmailRequest request) {
        UUID userId = oneTimeTokenService.consumeToken(request.token(), OneTimeToken.TYPE_EMAIL_VERIFICATION);
        userService.markEmailVerified(userId);
        return new MessageResponse("Email verified successfully.");
    }

    @Transactional
    public MessageResponse resendVerification(ResendVerificationRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        userService.findCredentialsByEmail(normalizedEmail).ifPresent(creds -> {
            if (!creds.emailVerified()) {
                String rawToken = oneTimeTokenService.issueToken(creds.userId(), OneTimeToken.TYPE_EMAIL_VERIFICATION);
                emailService.sendVerificationEmail(normalizedEmail, rawToken);
            }
        });
        return new MessageResponse(SIGNUP_MESSAGE);
    }

    @Transactional
    public AuthSuccessResponse login(LoginRequest request) {
        UserCredentialsView credentials = userService.findCredentialsByEmail(request.email())
                .orElseThrow(AuthService::invalidCredentials);

        if (credentials.passwordHash() == null
                || !passwordEncoder.matches(request.password(), credentials.passwordHash())) {
            throw invalidCredentials();
        }

        if (!credentials.emailVerified()) {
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

    @Transactional
    public MessageResponse logout(UUID authenticatedUserId, LogoutRequest request) {
        tokenService.revokeOnLogout(
                authenticatedUserId,
                request.refreshToken(),
                request.isAllDevices()
        );
        return new MessageResponse("Logged out.");
    }

    @Transactional
    public MessageResponse forgotPassword(ForgotPasswordRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        userService.findCredentialsByEmail(normalizedEmail).ifPresent(creds -> {
            String rawToken = oneTimeTokenService.issueToken(creds.userId(), OneTimeToken.TYPE_PASSWORD_RESET);
            emailService.sendPasswordResetEmail(normalizedEmail, rawToken);
        });
        return new MessageResponse(FORGOT_PASSWORD_MESSAGE);
    }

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
