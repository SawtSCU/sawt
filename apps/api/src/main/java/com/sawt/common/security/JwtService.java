package com.sawt.common.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.ResourceLoader;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.UUID;

/**
 * Issues and validates short-lived access JWTs (default 15 minutes) signed with RSA-2048 ({@code RS256}).
 * <p>
 * Configures the Spring Security {@link JwtDecoder} bean to verify {@code RS256} signatures against
 * the active and retired public keys in the published JWK Set while enforcing issuer, audience,
 * and expiration checks on every authenticated request.
 */
@Service
@EnableConfigurationProperties(JwtProperties.class)
public class JwtService {

    private final JwtProperties properties;
    private final JwtKeyMaterial keyMaterial;
    private final JWSSigner signer;

    public JwtService(JwtProperties properties) {
        this(properties, new DefaultResourceLoader());
    }

    @Autowired
    public JwtService(JwtProperties properties, ResourceLoader resourceLoader) {
        this.properties = properties;
        this.keyMaterial = JwtKeyMaterial.load(properties, resourceLoader);
        try {
            this.signer = new RSASSASigner(this.keyMaterial.signingKey());
        } catch (JOSEException ex) {
            throw new IllegalStateException("Failed to initialize RS256 JWT signer", ex);
        }
    }

    /**
     * Generates an {@code RS256}-signed access JWT with {@code kid} header, {@code sub} set to the
     * user's UUID, and a unique {@code jti}.
     *
     * @param userId unique identifier of the authenticated user
     * @return compact URL-safe serialized JWT string
     */
    public String issueAccessToken(UUID userId) {
        Instant now = Instant.now();
        Instant exp = now.plusSeconds(properties.accessTokenTtlSeconds());

        JWTClaimsSet claimsSet = new JWTClaimsSet.Builder()
                .subject(userId.toString())
                .issuer(properties.issuer())
                .audience(properties.audience())
                .issueTime(Date.from(now))
                .notBeforeTime(Date.from(now))
                .expirationTime(Date.from(exp))
                .jwtID(UUID.randomUUID().toString())
                .build();

        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.RS256)
                .type(JOSEObjectType.JWT)
                .keyID(keyMaterial.activeKeyId())
                .build();

        SignedJWT signedJWT = new SignedJWT(header, claimsSet);
        try {
            signedJWT.sign(signer);
            return signedJWT.serialize();
        } catch (JOSEException ex) {
            throw new IllegalStateException("Failed to sign access JWT", ex);
        }
    }

    /**
     * Returns the public JWK Set (RFC 7517) JSON representation containing only public RSA keys.
     *
     * @return JSON-serializable map with {@code keys} array
     */
    public Map<String, Object> publicJwkSet() {
        return keyMaterial.publicJwkSet().toJSONObject();
    }

    /**
     * Builds the {@link JwtDecoder} used by Spring Security's OAuth2 Resource Server filter chain.
     * <p>
     * Pins signature verification to {@code RS256} using the active and any configured previous
     * public keys, and rejects tokens whose {@code iss}, {@code aud}, or timestamps fail validation.
     *
     * @return configured {@link JwtDecoder} instance
     */
    @Bean
    public JwtDecoder jwtDecoder() {
        JWKSource<SecurityContext> jwkSource = new ImmutableJWKSet<>(keyMaterial.publicJwkSet());
        DefaultJWTProcessor<SecurityContext> jwtProcessor = new DefaultJWTProcessor<>();
        jwtProcessor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, jwkSource));

        NimbusJwtDecoder decoder = new NimbusJwtDecoder(jwtProcessor);

        OAuth2TokenValidator<Jwt> defaultValidators = JwtValidators.createDefaultWithIssuer(properties.issuer());
        OAuth2TokenValidator<Jwt> audienceValidator = jwt -> {
            if (jwt.getAudience() != null && jwt.getAudience().contains(properties.audience())) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_audience", "Audience does not match", null)
            );
        };

        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(defaultValidators, audienceValidator));
        return decoder;
    }
}
