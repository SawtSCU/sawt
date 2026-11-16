package com.sawt.auth;

import com.sawt.common.exception.ApiException;
import com.sawt.common.security.TokenHashUtils;
import com.sawt.user.UserService;
import com.sawt.user.dto.DeviceRegistrationCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class TokenServiceTest {

    @Autowired
    private TokenService tokenService;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private UserService userService;

    private UUID userId;
    private UUID clientDeviceId;
    private UUID internalDeviceId;

    @BeforeEach
    void setUp() {
        String email = "token-" + UUID.randomUUID() + "@example.com";
        userService.createAccountIfNotExists("Omar", "Ahmed", email, "$argon2id$v=19$m=65536,t=3,p=1$hash");
        this.userId = userService.findCredentialsByEmail(email).orElseThrow().userId();
        this.clientDeviceId = UUID.randomUUID();
        this.internalDeviceId = userService.registerOrUpdateDevice(
                userId,
                new DeviceRegistrationCommand(clientDeviceId, "android", "Pixel 8", null)
        );
    }

    @Test
    @DisplayName("Should store only SHA-256 hash and link replaced_by_id on rotation")
    void shouldStoreHashAndLinkReplacementOnRotate() {
        TokenService.IssuedRefreshToken t1 = tokenService.issueNewFamily(userId, internalDeviceId);
        TokenService.IssuedRefreshToken t2 = tokenService.rotate(t1.rawToken(), clientDeviceId);

        assertThat(t2.rawToken()).isNotEqualTo(t1.rawToken());

        RefreshToken r1 = refreshTokenRepository.findByTokenHash(TokenHashUtils.sha256Hex(t1.rawToken())).orElseThrow();
        RefreshToken r2 = refreshTokenRepository.findByTokenHash(TokenHashUtils.sha256Hex(t2.rawToken())).orElseThrow();

        assertThat(r1.isRevoked()).isTrue();
        assertThat(r1.getReplacedById()).isEqualTo(r2.getId());
        assertThat(r1.getFamilyId()).isEqualTo(r2.getFamilyId());
        assertThat(r2.isRevoked()).isFalse();
    }

    @Test
    @DisplayName("Replaying an already rotated token should revoke the entire family (zero grace window)")
    void replayingRotatedTokenRevokesEntireFamily() {
        TokenService.IssuedRefreshToken t1 = tokenService.issueNewFamily(userId, internalDeviceId);
        TokenService.IssuedRefreshToken t2 = tokenService.rotate(t1.rawToken(), clientDeviceId);

        // Replay old token t1 -> must throw REFRESH_TOKEN_REUSED
        assertThatThrownBy(() -> tokenService.rotate(t1.rawToken(), clientDeviceId))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getCode()).isEqualTo("REFRESH_TOKEN_REUSED"));

        // Verify the newly issued token t2 in the same family is now ALSO revoked!
        RefreshToken r2 = refreshTokenRepository.findByTokenHash(TokenHashUtils.sha256Hex(t2.rawToken())).orElseThrow();
        assertThat(r2.isRevoked()).isTrue();
    }
}
