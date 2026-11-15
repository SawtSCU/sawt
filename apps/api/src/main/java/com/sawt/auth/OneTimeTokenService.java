package com.sawt.auth;

import com.sawt.common.exception.ApiException;
import com.sawt.common.security.TokenHashUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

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

    private static ApiException invalidOrExpiredToken() {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "INVALID_OR_EXPIRED_TOKEN",
                "The token is invalid or has expired."
        );
    }
}
