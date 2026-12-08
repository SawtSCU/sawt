package com.sawt.auth;

import com.sawt.common.security.JwtService;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Map;

/**
 * Publishes the public RSA JSON Web Key Set (RFC 7517) used by PowerSync and downstream
 * services to verify RS256 access tokens issued by Sawt API.
 */
@RestController
public class JwksController {

    private static final CacheControl JWKS_CACHE_CONTROL = CacheControl.maxAge(Duration.ofMinutes(5))
            .cachePublic();

    private final JwtService jwtService;

    public JwksController(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    @GetMapping(value = "/.well-known/jwks.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> jwks() {
        return ResponseEntity.ok()
                .cacheControl(JWKS_CACHE_CONTROL)
                .body(jwtService.publicJwkSet());
    }
}
