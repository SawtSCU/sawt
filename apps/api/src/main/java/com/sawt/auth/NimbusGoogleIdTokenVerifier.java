package com.sawt.auth;

import com.sawt.common.exception.ApiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Verifies mobile-issued Google OIDC ID tokens locally against Google's RS256 JWKS.
 * Enforces algorithm pinning ({@code RS256}), timestamp validity, issuer allow-list,
 * configured OAuth client ID audience matching, and {@code email_verified = true}.
 */
@Component
@EnableConfigurationProperties(GoogleAuthProperties.class)
public class NimbusGoogleIdTokenVerifier implements GoogleIdTokenVerifier {

    private final GoogleAuthProperties properties;
    private final JwtDecoder jwtDecoder;

    @Autowired
    public NimbusGoogleIdTokenVerifier(GoogleAuthProperties properties) {
        this.properties = properties;
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(properties.jwkSetUri())
                .jwsAlgorithm(SignatureAlgorithm.RS256)
                .build();
        decoder.setJwtValidator(buildValidator(properties));
        this.jwtDecoder = decoder;
    }

    /**
     * Package-private constructor for unit testing with an in-memory RSA {@link NimbusJwtDecoder}.
     */
    NimbusGoogleIdTokenVerifier(GoogleAuthProperties properties, NimbusJwtDecoder customDecoder) {
        this.properties = properties;
        customDecoder.setJwtValidator(buildValidator(properties));
        this.jwtDecoder = customDecoder;
    }

    @Override
    public GoogleUserClaims verify(String idToken) {
        if (properties.clientIds().isEmpty()) {
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "GOOGLE_AUTH_NOT_CONFIGURED",
                    "Google authentication is not configured."
            );
        }

        final Jwt jwt;
        try {
            jwt = jwtDecoder.decode(idToken);
        } catch (JwtException ex) {
            throw invalidGoogleToken();
        }

        String sub = jwt.getSubject();
        String email = jwt.getClaimAsString("email");
        Boolean emailVerified = jwt.getClaimAsBoolean("email_verified");

        if (sub == null || sub.isBlank()
                || email == null || email.isBlank()
                || !Boolean.TRUE.equals(emailVerified)) {
            throw invalidGoogleToken();
        }

        return new GoogleUserClaims(
                sub.trim(),
                email.trim(),
                true,
                jwt.getClaimAsString("given_name"),
                jwt.getClaimAsString("family_name"),
                jwt.getClaimAsString("name"),
                jwt.getClaimAsString("picture")
        );
    }

    private static OAuth2TokenValidator<Jwt> buildValidator(GoogleAuthProperties properties) {
        OAuth2TokenValidator<Jwt> issuerValidator = jwt -> {
            Object issObj = jwt.getClaims().get("iss");
            String iss = issObj == null ? null : issObj.toString();
            if (iss != null && properties.allowedIssuers().contains(iss)) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_issuer", "Untrusted Google token issuer.", null)
            );
        };

        OAuth2TokenValidator<Jwt> audienceValidator = jwt -> {
            List<String> audiences = jwt.getAudience();
            if (audiences != null && audiences.stream().anyMatch(properties.clientIds()::contains)) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_audience", "Google token audience mismatch.", null)
            );
        };

        return new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(),
                issuerValidator,
                audienceValidator
        );
    }

    private static ApiException invalidGoogleToken() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "INVALID_GOOGLE_TOKEN",
                "Invalid or expired Google ID token."
        );
    }
}
