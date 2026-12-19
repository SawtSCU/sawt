package com.sawt.auth;

import com.sawt.common.audit.AuditContext;
import com.sawt.common.audit.AuditEventType;
import com.sawt.common.audit.Audited;
import com.sawt.common.exception.ApiException;
import com.sawt.common.security.TokenHashUtils;
import com.sawt.user.UserService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Manages stateful, rotating opaque refresh tokens in {@code refresh_tokens}.
 * Enforces single-use rotation, device binding, and zero-grace-window family revocation
 * whenever a previously rotated or revoked token is replayed.
 */
@Service
public class TokenService {

    public static final long REFRESH_TOKEN_TTL_SECONDS = 2592000L; // 30 days

    private final RefreshTokenRepository refreshTokenRepository;
    private final UserService userService;

    TokenService(
            RefreshTokenRepository refreshTokenRepository,
            UserService userService
    ) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.userService = userService;
    }

    public record IssuedRefreshToken(
            String rawToken,
            long expiresInSeconds,
            UUID userId
    ) {}

    /**
     * Starts a new refresh-token family for a login session on a specific registered device.
     */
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

    /**
     * Atomically rotates a refresh token under {@code FOR UPDATE} locking.
     * Uses {@code noRollbackFor = ApiException.class} so family revocation and security audit
     * entries commit even when {@code REFRESH_TOKEN_REUSED} is thrown.
     */
    @Transactional(noRollbackFor = ApiException.class)
    @Audited(
            value = AuditEventType.TOKEN_ROTATED,
            onFailure = AuditEventType.TOKEN_REUSE_DETECTED,
            independentOnFailure = false
    )
    public IssuedRefreshToken rotate(String rawRefreshToken, UUID clientDeviceId) {
        String tokenHash = TokenHashUtils.sha256Hex(rawRefreshToken);
        Instant now = Instant.now();

        RefreshToken current = refreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .orElseThrow(() -> {
                    AuditContext.skip();
                    return invalidRefreshToken();
                });

        // 1. Reuse detection (zero grace window): if already revoked/rotated, nuke the entire family
        if (current.isRevoked()) {
            refreshTokenRepository.revokeFamily(current.getFamilyId(), now);
            AuditContext.userId(current.getUserId());
            AuditContext.meta("familyId", current.getFamilyId().toString());
            throw new ApiException(
                    HttpStatus.UNAUTHORIZED,
                    "REFRESH_TOKEN_REUSED",
                    "Revoked or previously rotated refresh token presented."
            );
        }

        // 2. Expiry check
        if (current.isExpired(now)) {
            current.revoke(now);
            AuditContext.skip();
            throw invalidRefreshToken();
        }

        // 3. Verify the token is presented by the same physical device it was issued to
        UUID expectedInternalDeviceId = userService.findInternalDeviceId(current.getUserId(), clientDeviceId)
                .orElseThrow(() -> {
                    AuditContext.skip();
                    return invalidRefreshToken();
                });
        if (!current.getDeviceId().equals(expectedInternalDeviceId)) {
            AuditContext.skip();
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

        AuditContext.userId(current.getUserId());
        AuditContext.meta("familyId", current.getFamilyId().toString());

        return new IssuedRefreshToken(newRawToken, REFRESH_TOKEN_TTL_SECONDS, current.getUserId());
    }

    /**
     * Revokes all refresh tokens belonging to the given user (used by password reset and
     * account erasure pipelines). Idempotent across retries.
     */
    @Transactional
    public void revokeAllForUser(UUID userId) {
        refreshTokenRepository.revokeAllForUser(userId, Instant.now());
    }

    /**
     * Revokes either the presented refresh token (single-session logout) or all active
     * refresh tokens belonging to the authenticated user ({@code allDevices = true}).
     */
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
