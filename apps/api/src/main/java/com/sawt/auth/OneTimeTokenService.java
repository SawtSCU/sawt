package com.sawt.auth;

import com.sawt.common.exception.ApiException;
import com.sawt.common.security.TokenHashUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Manages short-lived, single-use tokens for email verification and password reset.
 * Raw tokens are returned only once to the caller/mailer; only SHA-256 hashes are persisted.
 */
@Service
public class OneTimeTokenService {

    private final OneTimeTokenRepository oneTimeTokenRepository;
    private final long ttlSeconds;

    public OneTimeTokenService(
            OneTimeTokenRepository oneTimeTokenRepository,
            @Value("${sawt.auth.one-time-token-ttl-seconds:600}") long ttlSeconds
    ) {
        this.oneTimeTokenRepository = oneTimeTokenRepository;
        this.ttlSeconds = ttlSeconds;
    }

    /**
     * Generates a 256-bit opaque token, stores its SHA-256 hash with a configurable TTL
     * (default 10 minutes), and returns the raw token for email delivery.
     */
    @Transactional
    public String issueToken(UUID userId, String type) {
        String rawToken = TokenHashUtils.generateOpaqueToken();
        String tokenHash = TokenHashUtils.sha256Hex(rawToken);
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(ttlSeconds);

        OneTimeToken entity = new OneTimeToken(
                UUID.randomUUID(),
                userId,
                type,
                tokenHash,
                expiresAt,
                now
        );
        oneTimeTokenRepository.save(entity);

        return rawToken;
    }

    /**
     * Atomically validates and consumes a single-use token under a pessimistic write lock
     * ({@code FOR UPDATE}) so concurrent submissions cannot reuse the same token.
     */
    @Transactional
    public UUID consumeToken(String rawToken, String type) {
        String tokenHash = TokenHashUtils.sha256Hex(rawToken);
        Instant now = Instant.now();

        OneTimeToken token = oneTimeTokenRepository.findByTokenHashAndTypeForUpdate(tokenHash, type)
                .orElseThrow(OneTimeTokenService::invalidOrExpiredToken);

        if (!token.isUsable(now)) {
            throw invalidOrExpiredToken();
        }

        token.markUsed(now);
        oneTimeTokenRepository.save(token);

        return token.getUserId();
    }

    /**
     * Marks all active (unused) tokens of the given type for a user as consumed.
     */
    @Transactional
    public void invalidateActiveTokens(UUID userId, String type) {
        oneTimeTokenRepository.markAllUsedByUserIdAndType(userId, type, Instant.now());
    }

    private static ApiException invalidOrExpiredToken() {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "INVALID_OR_EXPIRED_TOKEN",
                "The token is invalid or has expired."
        );
    }
}
