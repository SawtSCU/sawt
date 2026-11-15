package com.sawt.auth;

import com.sawt.auth.dto.AuthSuccessResponse;
import com.sawt.auth.dto.LoginRequest;
import com.sawt.auth.dto.LogoutRequest;
import com.sawt.auth.dto.MessageResponse;
import com.sawt.auth.dto.RefreshTokenRequest;
import com.sawt.auth.dto.RefreshTokenResponse;
import com.sawt.auth.dto.SignupRequest;
import com.sawt.auth.dto.SignupResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/signup")
    public ResponseEntity<SignupResponse> signup(@Valid @RequestBody SignupRequest request) {
        SignupResponse response = authService.signup(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PostMapping("/login")
    public ResponseEntity<AuthSuccessResponse> login(@Valid @RequestBody LoginRequest request) {
        AuthSuccessResponse response = authService.login(request);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/refresh")
    public ResponseEntity<RefreshTokenResponse> refresh(@Valid @RequestBody RefreshTokenRequest request) {
        RefreshTokenResponse response = authService.refresh(request);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/logout")
    public ResponseEntity<MessageResponse> logout(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody LogoutRequest request
    ) {
        UUID userId = UUID.fromString(jwt.getSubject());
        MessageResponse response = authService.logout(userId, request);
        return ResponseEntity.ok(response);
    }
}
