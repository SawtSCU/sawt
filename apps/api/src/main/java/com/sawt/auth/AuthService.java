package com.sawt.auth;

import com.sawt.auth.dto.AuthSuccessResponse;
import com.sawt.auth.dto.DeviceDto;
import com.sawt.auth.dto.LoginRequest;
import com.sawt.auth.dto.SignupRequest;
import com.sawt.auth.dto.SignupResponse;
import com.sawt.common.exception.ApiException;
import com.sawt.common.exception.ValidationErrorDetail;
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
import java.util.UUID;

@Service
public class AuthService {

    private static final String SIGNUP_MESSAGE =
        "If this email can be registered, a verification email has been sent.";
    private static final long REFRESH_TOKEN_TTL_SECONDS = 2592000L; // 30 days

    private final UserService userService;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final JwtProperties jwtProperties;

    public AuthService(
        UserService userService,
        PasswordEncoder passwordEncoder,
        JwtService jwtService,
        JwtProperties jwtProperties
    ) {
        this.userService = userService;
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

        // Anti-enumeration: always return identical 201 response whether created or already existing
        userService.createAccountIfNotExists(
            request.firstName(),
            request.lastName(),
            normalizedEmail,
            passwordHash
        );

        return new SignupResponse(
            new SignupResponse.SignupData(normalizedEmail, false),
            SIGNUP_MESSAGE
        );
    }

    @Transactional
    public AuthSuccessResponse login(LoginRequest request) {
        UserCredentialsView credentials = userService.findCredentialsByEmail(request.email())
            .orElseThrow(AuthService::invalidCredentials);

        if (credentials.passwordHash() == null
            || !passwordEncoder.matches(request.password(), credentials.passwordHash())) {
            throw invalidCredentials();
        }

        DeviceDto deviceDto = request.device();
        userService.registerOrUpdateDevice(
            credentials.userId(),
            new DeviceRegistrationCommand(
                deviceDto.deviceId(),
                deviceDto.platform(),
                deviceDto.name(),
                deviceDto.pushToken()
            )
        );

        String accessToken = jwtService.issueAccessToken(credentials.userId());

        String placeholderRefreshToken = UUID.randomUUID().toString();
        UserSummaryDto userSummary = userService.getUserSummary(credentials.userId());

        return new AuthSuccessResponse(
            new AuthSuccessResponse.AuthData(
                accessToken,
                jwtProperties.accessTokenTtlSeconds(),
                placeholderRefreshToken,
                REFRESH_TOKEN_TTL_SECONDS,
                userSummary
            ),
            null
        );
    }

    private static ApiException invalidCredentials() {
        return new ApiException(
            HttpStatus.UNAUTHORIZED,
            "INVALID_CREDENTIALS",
            "Invalid email or password."
        );
    }
}
