package com.sawt.account.steps;

import com.sawt.account.spi.ErasureStep;
import com.sawt.auth.TokenService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Ensures all refresh tokens for the user are revoked before deleting the user record. */
@Component
@Order(20)
@RequiredArgsConstructor
class SessionRevocationErasureStep implements ErasureStep {

    private final TokenService tokenService;

    @Override
    public String name() {
        return "session";
    }

    @Override
    public void execute(UUID userId) {
        tokenService.revokeAllForUser(userId);
    }
}
