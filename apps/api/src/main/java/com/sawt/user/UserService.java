package com.sawt.user;

import com.sawt.common.exception.ApiException;
import com.sawt.user.dto.DeviceRegistrationCommand;
import com.sawt.user.dto.GoogleUserProvisionCommand;
import com.sawt.user.dto.GoogleUserProvisionResult;
import com.sawt.user.dto.SetupStatusResponse;
import com.sawt.user.dto.SetupStep;
import com.sawt.user.dto.UpdateOnboardingProfileRequest;
import com.sawt.user.dto.UpdateProfileRequest;
import com.sawt.user.dto.UpdateSetupStatusRequest;
import com.sawt.user.dto.UserCredentialsView;
import com.sawt.user.dto.UserProfileResponse;
import com.sawt.user.dto.UserSummaryDto;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Public facade of the {@code com.sawt.user} vertical slice.
 * Owns user accounts, profiles, registered devices, and the 4-step onboarding state machine;
 * other slices (such as {@code com.sawt.auth}) must coordinate through this service rather
 * than accessing user repositories or entities directly.
 */
@Service
public class UserService {

    private final UserRepository userRepository;
    private final UserProfileRepository userProfileRepository;
    private final SetupProgressRepository setupProgressRepository;
    private final DeviceRepository deviceRepository;

    UserService(
            UserRepository userRepository,
            UserProfileRepository userProfileRepository,
            SetupProgressRepository setupProgressRepository,
            DeviceRepository deviceRepository
    ) {
        this.userRepository = userRepository;
        this.userProfileRepository = userProfileRepository;
        this.setupProgressRepository = setupProgressRepository;
        this.deviceRepository = deviceRepository;
    }

    /**
     * Atomically creates a {@code User}, {@code UserProfile}, and initial {@code SetupProgress}
     * if the normalized email is not yet registered; returns empty otherwise (anti-enumeration).
     *
     * @param firstName user's given name
     * @param lastName user's family name
     * @param rawEmail user's email address (normalized to lowercase internally)
     * @param passwordHash encoded Argon2id password hash
     * @return optional containing the newly generated user UUID if created, or empty if email is already registered
     */
    @Transactional
    public Optional<UUID> createAccountIfNotExists(
            String firstName,
            String lastName,
            String rawEmail,
            String passwordHash
    ) {
        String normalizedEmail = normalizeEmail(rawEmail);
        if (userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            return Optional.empty();
        }

        UUID userId = UUID.randomUUID();
        User user = new User(userId, normalizedEmail, passwordHash);
        userRepository.save(user);

        String pictureUrl = buildDefaultAvatarUrl(firstName, lastName);
        UserProfile profile = new UserProfile(userId, firstName.trim(), lastName.trim(), pictureUrl);
        userProfileRepository.save(profile);

        SetupProgress setupProgress = new SetupProgress(userId);
        setupProgressRepository.save(setupProgress);

        return Optional.of(userId);
    }

    /**
     * Resolves an existing Google user by {@code google_sub}, links a matching email account
     * (clearing any unverified password hash to prevent pre-hijacking), or atomically provisions
     * a new {@code User}, {@code UserProfile}, and initial {@code SetupProgress}.
     *
     * @param command verified Google identity claims
     * @return provisioning result indicating the user UUID and whether the account was created or linked
     * @throws ApiException with {@code 409 CONFLICT} if the email is already linked to a different Google {@code sub}
     */
    @Transactional
    public GoogleUserProvisionResult findOrProvisionGoogleUser(GoogleUserProvisionCommand command) {
        Optional<User> byGoogleSub = userRepository.findByGoogleSub(command.googleSub());
        if (byGoogleSub.isPresent()) {
            return new GoogleUserProvisionResult(byGoogleSub.get().getId(), false, false, false);
        }

        String normalizedEmail = normalizeEmail(command.email());
        Optional<User> byEmail = userRepository.findByEmailIgnoreCase(normalizedEmail);
        if (byEmail.isPresent()) {
            User existing = byEmail.get();
            if (existing.getGoogleSub() != null && !existing.getGoogleSub().equals(command.googleSub())) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "GOOGLE_ACCOUNT_CONFLICT",
                        "This email is already linked to another Google account."
                );
            }
            boolean wasUnverified = !existing.isEmailVerified();
            existing.linkGoogleAccount(command.googleSub(), Instant.now(), wasUnverified);
            userRepository.save(existing);
            return new GoogleUserProvisionResult(existing.getId(), false, true, wasUnverified);
        }

        UUID userId = UUID.randomUUID();
        Instant now = Instant.now();
        User user = User.createGoogleUser(userId, normalizedEmail, command.googleSub(), now);
        userRepository.save(user);

        String safeFirstName = sanitizeNamePart(command.firstName(), emailLocalPart(normalizedEmail));
        String safeLastName = sanitizeNamePart(command.lastName(), "User");
        String safePictureUrl = sanitizePictureUrl(command.pictureUrl(), safeFirstName, safeLastName);

        UserProfile profile = new UserProfile(userId, safeFirstName, safeLastName, safePictureUrl);
        userProfileRepository.save(profile);

        SetupProgress setupProgress = new SetupProgress(userId);
        setupProgressRepository.save(setupProgress);

        return new GoogleUserProvisionResult(userId, true, false, false);
    }

    /**
     * Queries user identity credentials by email address for authentication verification.
     *
     * @param rawEmail email address to query
     * @return optional containing read-only credentials view if the account exists
     */
    @Transactional(readOnly = true)
    public Optional<UserCredentialsView> findCredentialsByEmail(String rawEmail) {
        String normalizedEmail = normalizeEmail(rawEmail);
        return userRepository.findByEmailIgnoreCase(normalizedEmail)
                .map(u -> new UserCredentialsView(
                        u.getId(),
                        u.getEmail(),
                        u.getPasswordHash(),
                        u.isEmailVerified()
                ));
    }

    /**
     * Registers a new client device or updates metadata/last-seen timestamp for an existing one.
     *
     * @param userId user account UUID
     * @param command device registration payload containing platform, name, and push token
     * @return internal database UUID of the registered device
     */
    @Transactional
    public UUID registerOrUpdateDevice(UUID userId, DeviceRegistrationCommand command) {
        return deviceRepository.findByUserIdAndDeviceId(userId, command.deviceId())
                .map(existing -> {
                    existing.updateActivity(command.platform(), command.name(), command.pushToken());
                    return existing.getId();
                })
                .orElseGet(() -> {
                    Device device = new Device(
                            UUID.randomUUID(),
                            userId,
                            command.deviceId(),
                            command.platform(),
                            command.name(),
                            command.pushToken()
                    );
                    return deviceRepository.save(device).getId();
                });
    }

    /**
     * Resolves the internal database device ID for a given user and client-provided device ID.
     */
    @Transactional(readOnly = true)
    public Optional<UUID> findInternalDeviceId(UUID userId, UUID clientDeviceId) {
        return deviceRepository.findByUserIdAndDeviceId(userId, clientDeviceId)
                .map(Device::getId);
    }

    /**
     * Checks whether the specified user account still exists in PostgreSQL.
     */
    @Transactional(readOnly = true)
    public boolean userExists(UUID userId) {
        return userRepository.existsById(userId);
    }

    /**
     * Checks whether the specified client-provided device ID is registered to the given user.
     */
    @Transactional(readOnly = true)
    public boolean ownsDevice(UUID userId, UUID clientDeviceId) {
        return deviceRepository.findByUserIdAndDeviceId(userId, clientDeviceId).isPresent();
    }

    /**
     * Retrieves aggregated user account summary and active setup progression state.
     */
    @Transactional(readOnly = true)
    public UserSummaryDto getUserSummary(UUID userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalStateException("User not found: " + userId));
        UserProfile profile = userProfileRepository.findById(userId)
                .orElseThrow(() -> new IllegalStateException("UserProfile not found: " + userId));
        SetupStep setupStep = setupProgressRepository.findById(userId)
                .map(SetupProgress::getCurrentStep)
                .orElse(SetupStep.CONNECTION);

        return new UserSummaryDto(
                user.getId(),
                profile.getFirstName(),
                profile.getLastName(),
                user.getEmail(),
                profile.getPictureUrl(),
                setupStep
        );
    }

    /**
     * Retrieves detailed profile data and setup step for the specified user.
     */
    @Transactional(readOnly = true)
    public UserProfileResponse getProfile(UUID userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalStateException("User not found: " + userId));
        UserProfile profile = userProfileRepository.findById(userId)
                .orElseThrow(() -> new IllegalStateException("UserProfile not found: " + userId));
        SetupStep setupStep = setupProgressRepository.findById(userId)
                .map(SetupProgress::getCurrentStep)
                .orElse(SetupStep.CONNECTION);

        return new UserProfileResponse(
                new UserProfileResponse.ProfileData(
                        user.getId(),
                        user.getEmail(),
                        profile.getFirstName(),
                        profile.getLastName(),
                        profile.getPictureUrl(),
                        profile.getArabicAudioLanguage(),
                        profile.getSignLanguageDialect(),
                        profile.getInterfaceLanguage(),
                        setupStep
                )
        );
    }

    /**
     * Updates user profile names and returns the refreshed profile.
     */
    @Transactional
    public UserProfileResponse updateProfile(UUID userId, UpdateProfileRequest request) {
        UserProfile profile = userProfileRepository.findById(userId)
                .orElseThrow(() -> new IllegalStateException("UserProfile not found: " + userId));

        profile.updateNames(request.firstName(), request.lastName());
        userProfileRepository.save(profile);

        return getProfile(userId);
    }

    /**
     * Updates language and dialect preferences configured during onboarding.
     */
    @Transactional
    public UserProfileResponse updateOnboardingProfile(UUID userId, UpdateOnboardingProfileRequest request) {
        UserProfile profile = userProfileRepository.findById(userId)
                .orElseThrow(() -> new IllegalStateException("UserProfile not found: " + userId));

        profile.updateOnboardingLanguages(
                request.arabicAudioLanguage(),
                request.signLanguageDialect(),
                request.interfaceLanguage()
        );
        userProfileRepository.save(profile);

        return getProfile(userId);
    }

    /**
     * Advances the 4-step onboarding state machine ({@code CONNECTION -> CALIBRATION ->
     * EMERGENCY_SETUP -> PHONE_COMPATIBILITY -> COMPLETED}), rejecting skipped steps.
     *
     * @param userId user account UUID
     * @param request requested step completion payload
     * @return updated setup progress status response
     */
    @Transactional
    public SetupStatusResponse updateSetupStatus(UUID userId, UpdateSetupStatusRequest request) {
        SetupProgress progress = setupProgressRepository.findById(userId)
                .orElseThrow(() -> new IllegalStateException("SetupProgress not found: " + userId));

        progress.completeStep(request.step(), Instant.now());
        setupProgressRepository.save(progress);

        return new SetupStatusResponse(
                new SetupStatusResponse.SetupStatusData(
                        progress.getCurrentStep(),
                        progress.getConnectionCompletedAt(),
                        progress.getCalibrationCompletedAt(),
                        progress.getEmergencySetupCompletedAt(),
                        progress.getPhoneCompatibilityCompletedAt()
                )
        );
    }

    /**
     * Marks the user's email as verified in the database.
     *
     * @param userId user account UUID
     */
    @Transactional
    public void markEmailVerified(UUID userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalStateException("User not found: " + userId));
        user.markEmailVerified(Instant.now());
        userRepository.save(user);
    }

    /**
     * Updates the password hash for the specified user account.
     *
     * @param userId user account UUID
     * @param newPasswordHash encoded Argon2id password hash
     */
    @Transactional
    public void updatePassword(UUID userId, String newPasswordHash) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalStateException("User not found: " + userId));
        user.updatePasswordHash(newPasswordHash);
        userRepository.save(user);
    }

    private static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private static String buildDefaultAvatarUrl(String firstName, String lastName) {
        String fullName = firstName.trim() + " " + lastName.trim();
        String encoded = URLEncoder.encode(fullName, StandardCharsets.UTF_8);
        return "https://ui-avatars.com/api/?name=" + encoded;
    }

    private static String sanitizeNamePart(String raw, String fallback) {
        String candidate = (raw != null && !raw.isBlank()) ? raw.trim() : fallback;
        if (candidate == null || candidate.isBlank()) {
            candidate = "User";
        }
        return candidate.length() > 50 ? candidate.substring(0, 50) : candidate;
    }

    private static String emailLocalPart(String normalizedEmail) {
        int atIndex = normalizedEmail.indexOf('@');
        return atIndex > 0 ? normalizedEmail.substring(0, atIndex) : "User";
    }

    private static String sanitizePictureUrl(String pictureUrl, String firstName, String lastName) {
        if (pictureUrl != null && !pictureUrl.isBlank()) {
            String trimmed = pictureUrl.trim();
            if (trimmed.startsWith("https://") && trimmed.length() <= 512) {
                return trimmed;
            }
        }
        return buildDefaultAvatarUrl(firstName, lastName);
    }
}
