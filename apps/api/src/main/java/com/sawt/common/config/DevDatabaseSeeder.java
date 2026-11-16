package com.sawt.common.config;

import com.sawt.user.UserService;
import com.sawt.user.dto.DeviceRegistrationCommand;
import com.sawt.user.dto.SetupStep;
import com.sawt.user.dto.UpdateOnboardingProfileRequest;
import com.sawt.user.dto.UpdateSetupStatusRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "sawt.seed.enabled", havingValue = "true")
public class DevDatabaseSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DevDatabaseSeeder.class);
    private static final String DEFAULT_DEV_PASSWORD = "Password123!";
    private static final UUID DEFAULT_DEVICE_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private final UserService userService;
    private final PasswordEncoder passwordEncoder;
    private final ConfigurableApplicationContext context;
    private final boolean exitOnComplete;

    public DevDatabaseSeeder(
            UserService userService,
            PasswordEncoder passwordEncoder,
            ConfigurableApplicationContext context,
            @Value("${sawt.seed.exit-on-complete:false}") boolean exitOnComplete
    ) {
        this.userService = userService;
        this.passwordEncoder = passwordEncoder;
        this.context = context;
        this.exitOnComplete = exitOnComplete;
    }

    @Override
    public void run(ApplicationArguments args) {
        log.info("Starting idempotent development database seeding...");
        String passwordHash = passwordEncoder.encode(DEFAULT_DEV_PASSWORD);

        seedCompletedUser(passwordHash);
        seedOnboardingUser(passwordHash);
        seedUnverifiedUser(passwordHash);

        log.info("Development database seeding complete.");
        if (exitOnComplete) {
            int exitCode = SpringApplication.exit(context, () -> 0);
            System.exit(exitCode);
        }
    }

    private void seedCompletedUser(String passwordHash) {
        Optional<UUID> created = userService.createAccountIfNotExists(
                "Omar",
                "Ahmed",
                "omar@sawt.app",
                passwordHash
        );
        if (created.isEmpty()) {
            log.info("Seed user omar@sawt.app already exists; skipping.");
            return;
        }

        UUID userId = created.get();
        userService.markEmailVerified(userId);
        userService.updateOnboardingProfile(
                userId,
                new UpdateOnboardingProfileRequest("ar-EG", "egyptian", "ar")
        );
        for (SetupStep step : List.of(
                SetupStep.CONNECTION,
                SetupStep.CALIBRATION,
                SetupStep.EMERGENCY_SETUP,
                SetupStep.PHONE_COMPATIBILITY
        )) {
            userService.updateSetupStatus(userId, new UpdateSetupStatusRequest(step));
        }
        userService.registerOrUpdateDevice(
                userId,
                new DeviceRegistrationCommand(DEFAULT_DEVICE_ID, "android", "Dev Pixel 8", null)
        );
        log.info("Seeded verified & completed user: omar@sawt.app (password: {})", DEFAULT_DEV_PASSWORD);
    }

    private void seedOnboardingUser(String passwordHash) {
        Optional<UUID> created = userService.createAccountIfNotExists(
                "Nour",
                "Hassan",
                "onboarding@sawt.app",
                passwordHash
        );
        if (created.isEmpty()) {
            log.info("Seed user onboarding@sawt.app already exists; skipping.");
            return;
        }

        userService.markEmailVerified(created.get());
        log.info("Seeded verified onboarding user: onboarding@sawt.app (password: {})", DEFAULT_DEV_PASSWORD);
    }

    private void seedUnverifiedUser(String passwordHash) {
        Optional<UUID> created = userService.createAccountIfNotExists(
                "Salma",
                "Ali",
                "unverified@sawt.app",
                passwordHash
        );
        if (created.isEmpty()) {
            log.info("Seed user unverified@sawt.app already exists; skipping.");
            return;
        }
        log.info("Seeded unverified user: unverified@sawt.app (password: {})", DEFAULT_DEV_PASSWORD);
    }
}
