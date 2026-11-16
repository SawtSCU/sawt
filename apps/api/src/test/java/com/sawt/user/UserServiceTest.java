package com.sawt.user;

import com.sawt.user.dto.DeviceRegistrationCommand;
import com.sawt.user.dto.SetupStep;
import com.sawt.user.dto.UserCredentialsView;
import com.sawt.user.dto.UserSummaryDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Transactional
class UserServiceTest {

    @Autowired
    private UserService userService;

    @Test
    @DisplayName("Should create user, profile with default avatar, and setup_progress at CONNECTION")
    void shouldCreateAccountAndInitializeProfileAndSetup() {
        Optional<UUID> createdUserId = userService.createAccountIfNotExists(
                "Omar",
                "Ahmed",
                "Omar@Example.com",
                "$argon2id$v=19$m=65536,t=3,p=1$dummyhash"
        );

        assertThat(createdUserId).isPresent();

        Optional<UserCredentialsView> creds = userService.findCredentialsByEmail("omar@example.com");
        assertThat(creds).isPresent();
        assertThat(creds.get().email()).isEqualTo("omar@example.com");
        assertThat(creds.get().emailVerified()).isFalse();

        UserSummaryDto summary = userService.getUserSummary(creds.get().userId());
        assertThat(summary.firstName()).isEqualTo("Omar");
        assertThat(summary.lastName()).isEqualTo("Ahmed");
        assertThat(summary.pictureUrl()).isEqualTo("https://ui-avatars.com/api/?name=Omar+Ahmed");
        assertThat(summary.setupStatus()).isEqualTo(SetupStep.CONNECTION);
    }

    @Test
    @DisplayName("Should return empty when email already exists (case-insensitive)")
    void shouldNotCreateDuplicateAccount() {
        userService.createAccountIfNotExists("Omar", "Ahmed", "dup@example.com", "hash1");
        Optional<UUID> secondAttempt = userService.createAccountIfNotExists("Other", "Name", "DUP@example.com", "hash2");

        assertThat(secondAttempt).isEmpty();
    }

    @Test
    @DisplayName("Should upsert device row on repeated logins from same physical deviceId")
    void shouldUpsertDevice() {
        userService.createAccountIfNotExists("Omar", "Ahmed", "device@example.com", "hash1");
        UUID userId = userService.findCredentialsByEmail("device@example.com").orElseThrow().userId();
        UUID physicalDeviceId = UUID.randomUUID();

        UUID id1 = userService.registerOrUpdateDevice(
                userId,
                new DeviceRegistrationCommand(physicalDeviceId, "android", "Pixel 8", "token-1")
        );
        UUID id2 = userService.registerOrUpdateDevice(
                userId,
                new DeviceRegistrationCommand(physicalDeviceId, "android", "Pixel 8 Pro", "token-2")
        );

        assertThat(id1).isEqualTo(id2);
    }
}
