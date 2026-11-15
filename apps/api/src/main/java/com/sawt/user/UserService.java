package com.sawt.user;

import com.sawt.user.dto.DeviceRegistrationCommand;
import com.sawt.user.dto.SetupStep;
import com.sawt.user.dto.UserCredentialsView;
import com.sawt.user.dto.UserSummaryDto;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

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

    @Transactional
    public boolean createAccountIfNotExists(
            String firstName,
            String lastName,
            String rawEmail,
            String passwordHash
    ) {
        String normalizedEmail = normalizeEmail(rawEmail);
        if (userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            return false;
        }

        UUID userId = UUID.randomUUID();
        User user = new User(userId, normalizedEmail, passwordHash);
        userRepository.save(user);

        String pictureUrl = buildDefaultAvatarUrl(firstName, lastName);
        UserProfile profile = new UserProfile(userId, firstName.trim(), lastName.trim(), pictureUrl);
        userProfileRepository.save(profile);

        SetupProgress setupProgress = new SetupProgress(userId);
        setupProgressRepository.save(setupProgress);

        return true;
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

    private static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private static String buildDefaultAvatarUrl(String firstName, String lastName) {
        String fullName = firstName.trim() + " " + lastName.trim();
        String encoded = URLEncoder.encode(fullName, StandardCharsets.UTF_8);
        return "https://ui-avatars.com/api/?name=" + encoded;
    }
}
