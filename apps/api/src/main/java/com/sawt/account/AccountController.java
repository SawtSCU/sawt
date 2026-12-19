package com.sawt.account;

import com.sawt.account.dto.CancelDeletionRequest;
import com.sawt.account.dto.DeleteAccountRequest;
import com.sawt.account.dto.DeleteAccountResponse;
import com.sawt.auth.dto.MessageResponse;
import com.sawt.common.security.JwtUtils;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST endpoints for the staged account deletion (erasure) pipeline.
 */
@RestController
@RequiredArgsConstructor
public class AccountController {

    private final ErasureService erasureService;

    @DeleteMapping("/api/v1/users/me")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public DeleteAccountResponse requestDeletion(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody DeleteAccountRequest request
    ) {
        return erasureService.requestDeletion(JwtUtils.userId(jwt), request);
    }

    @PostMapping("/api/v1/auth/cancel-deletion")
    @ResponseStatus(HttpStatus.OK)
    public MessageResponse cancelDeletion(@Valid @RequestBody CancelDeletionRequest request) {
        return erasureService.cancelDeletion(request);
    }
}
