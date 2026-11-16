package com.sawt.auth;

import com.sawt.common.audit.AuditEventType;
import com.sawt.common.audit.AuditService;
import com.sawt.common.exception.ApiException;
import com.sawt.common.security.TokenHashUtils;
import com.sawt.user.UserService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Service
public class TokenService {

    public static final long REFRESH_TOKEN_TTL_SECONDS = 2592000L; // 30 days

    private final RefreshTokenRepository refreshTokenRepository;
    private final UserService userService;
    private final AuditService auditService;

    TokenService(
            RefreshTokenRepository refreshTokenRepository,
            UserService userService,
            AuditService auditService
    ) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.userService = userService;
        this.auditService = auditService;
    }

    public record IssuedRefreshToken(
            String rawToken,
            long expiresInSeconds,
            UUID userId
    ) {}

    @Transactional
    public IssuedRefreshToken issueNewFamily(UUID userId, UUID internalDeviceId) {
        String rawToken = TokenHashUtils.generateOpaqueToken();
        String tokenHash = TokenHashUtils.sha256Hex(rawToken);
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(REFRESH_TOKEN_TTL_SECONDS);

        RefreshToken entity = new RefreshToken(
                UUID.randomUUID(),
                userId,
                internalDeviceId,
                tokenHash,
                UUID.randomUUID(),
                now,
                expiresAt
        );
        refreshTokenRepository.save(entity);

        return new IssuedRefreshToken(rawToken, REFRESH_TOKEN_TTL_SECONDS, userId);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public IssuedRefreshToken rotate(String rawRefreshToken, UUID clientDeviceId) {
        String tokenHash = TokenHashUtils.sha256Hex(rawRefreshToken);
        Instant now = Instant.now();

        RefreshToken current = refreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .orElseThrow(TokenService::invalidRefreshToken);

        // 1. Reuse detection (zero grace window): if already revoked/rotated, nuke the entire family
        if (current.isRevoked()) {
            refreshTokenRepository.revokeFamily(current.getFamilyId(), now);
            auditService.log(
                    AuditEventType.TOKEN_REUSE_DETECTED,
                    current.getUserId(),
                    Map.of("familyId", current.getFamilyId().toString())
            );
            throw new ApiException(
                    HttpStatus.UNAUTHORIZED,
                    "REFRESH_TOKEN_REUSED",
                    "Revoked or previously rotated refresh token presented."
            );
        }

        // 2. Expiry check
        if (current.isExpired(now)) {
            current.revoke(now);
            throw invalidRefreshToken();
        }

        // 3. Verify the token is presented by the same physical device it was issued to
        UUID expectedInternalDeviceId = userService.findInternalDeviceId(current.getUserId(), clientDeviceId)
                .orElseThrow(TokenService::invalidRefreshToken);
        if (!current.getDeviceId().equals(expectedInternalDeviceId)) {
            throw invalidRefreshToken();
        }

        // 4. Issue replacement token in the same family and link replaced_by_id
        String newRawToken = TokenHashUtils.generateOpaqueToken();
        String newTokenHash = TokenHashUtils.sha256Hex(newRawToken);
        UUID newTokenId = UUID.randomUUID();

        RefreshToken replacement = new RefreshToken(
                newTokenId,
                current.getUserId(),
                current.getDeviceId(),
                newTokenHash,
                current.getFamilyId(),
                now,
                now.plusSeconds(REFRESH_TOKEN_TTL_SECONDS)
        );
        refreshTokenRepository.saveAndFlush(replacement);

        current.markRotated(newTokenId, now);
        refreshTokenRepository.saveAndFlush(current);

        auditService.log(
                AuditEventType.TOKEN_ROTATED,
                current.getUserId(),
                Map.of("familyId", current.getFamilyId().toString())
        );

        return new IssuedRefreshToken(newRawToken, REFRESH_TOKEN_TTL_SECONDS, current.getUserId());
    }

    @Transactional
    public void revokeOnLogout(UUID authenticatedUserId, String rawRefreshToken, boolean allDevices) {
        Instant now = Instant.now();
        if (allDevices) {
            refreshTokenRepository.revokeAllForUser(authenticatedUserId, now);
            return;
        }

        String tokenHash = TokenHashUtils.sha256Hex(rawRefreshToken);
        refreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .filter(rt -> rt.getUserId().equals(authenticatedUserId))
                .ifPresent(rt -> rt.revoke(now));
    }

    private static ApiException invalidRefreshToken() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "INVALID_REFRESH_TOKEN",
                "The refresh token is invalid or expired."
        );
    }
}
