package com.sawt.user;

import com.sawt.common.security.JwtUtils;
import com.sawt.user.dto.SetupStatusResponse;
import com.sawt.user.dto.UpdateOnboardingProfileRequest;
import com.sawt.user.dto.UpdateProfileRequest;
import com.sawt.user.dto.UpdateSetupStatusRequest;
import com.sawt.user.dto.UserProfileResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST controller exposing user profile management and onboarding progression
 * endpoints under {@code /api/v1}.
 * <p>
 * Authenticated endpoints resolve the caller's unique identifier directly from
 * the verified
 * {@code sub} claim of the Bearer JWT supplied by the OAuth2 Resource Server.
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class UserController {

    private final UserService userService;

    /**
     * Retrieves the profile, preferences, and active setup status of the currently
     * authenticated user.
     */
    @GetMapping("/me")
    public UserProfileResponse getMe(@AuthenticationPrincipal Jwt jwt) {
        return userService.getProfile(JwtUtils.userId(jwt));
    }

    /**
     * Updates display names (first name, last name) for the currently authenticated
     * user.
     */
    @PatchMapping("/me")
    public UserProfileResponse updateMe(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody UpdateProfileRequest request) {
        return userService.updateProfile(JwtUtils.userId(jwt), request);
    }

    /**
     * Updates language and dialect settings configured during user onboarding.
     */
    @PatchMapping("/users/me/onboarding-profile")
    public UserProfileResponse updateOnboardingProfile(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody UpdateOnboardingProfileRequest request) {
        return userService.updateOnboardingProfile(JwtUtils.userId(jwt), request);
    }

    /**
     * Advances the onboarding state machine by completing the specified setup step.
     */
    @PatchMapping("/users/me/setup-status")
    public SetupStatusResponse updateSetupStatus(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody UpdateSetupStatusRequest request) {
        return userService.updateSetupStatus(JwtUtils.userId(jwt), request);
    }
}
