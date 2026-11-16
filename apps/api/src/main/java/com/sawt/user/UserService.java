package com.sawt.user;

import com.sawt.user.dto.DeviceRegistrationCommand;
import com.sawt.user.dto.SetupStatusResponse;
import com.sawt.user.dto.SetupStep;
import com.sawt.user.dto.UpdateOnboardingProfileRequest;
import com.sawt.user.dto.UpdateProfileRequest;
import com.sawt.user.dto.UpdateSetupStatusRequest;
import com.sawt.user.dto.UserCredentialsView;
import com.sawt.user.dto.UserProfileResponse;
import com.sawt.user.dto.UserSummaryDto;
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

    @Transactional(readOnly = true)
    public Optional<UUID> findInternalDeviceId(UUID userId, UUID clientDeviceId) {
        return deviceRepository.findByUserIdAndDeviceId(userId, clientDeviceId)
                .map(Device::getId);
    }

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

    @Transactional
    public UserProfileResponse updateProfile(UUID userId, UpdateProfileRequest request) {
        UserProfile profile = userProfileRepository.findById(userId)
                .orElseThrow(() -> new IllegalStateException("UserProfile not found: " + userId));

        profile.updateNames(request.firstName(), request.lastName());
        userProfileRepository.save(profile);

        return getProfile(userId);
    }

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

    @Transactional
    public void markEmailVerified(UUID userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalStateException("User not found: " + userId));
        user.markEmailVerified(Instant.now());
        userRepository.save(user);
    }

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
}
