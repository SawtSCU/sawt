package com.sawt.auth;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sawt.common.exception.ApiException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NimbusGoogleIdTokenVerifierTest {

    private static final String CLIENT_ID = "test-web-client-id.apps.googleusercontent.com";

    private static RSAPublicKey publicKey;
    private static RSAPrivateKey privateKey;
    private static RSAPrivateKey otherPrivateKey;

    @BeforeAll
    static void initKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);

        KeyPair primary = generator.generateKeyPair();
        publicKey = (RSAPublicKey) primary.getPublic();
        privateKey = (RSAPrivateKey) primary.getPrivate();

        KeyPair secondary = generator.generateKeyPair();
        otherPrivateKey = (RSAPrivateKey) secondary.getPrivate();
    }

    private NimbusGoogleIdTokenVerifier createVerifier(List<String> clientIds) {
        GoogleAuthProperties props = new GoogleAuthProperties(
                clientIds,
                "https://www.googleapis.com/oauth2/v3/certs",
                List.of("https://accounts.google.com", "accounts.google.com")
        );
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(publicKey).build();
        return new NimbusGoogleIdTokenVerifier(props, decoder);
    }

    private static String signToken(JWTClaimsSet claims, RSAPrivateKey signingKey) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    private static JWTClaimsSet.Builder baseClaims() {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder()
                .subject("google-sub-123")
                .issuer("https://accounts.google.com")
                .audience(CLIENT_ID)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim("email", "omar@gmail.com")
                .claim("email_verified", true)
                .claim("given_name", "Omar")
                .claim("family_name", "Ahmed")
                .claim("name", "Omar Ahmed")
                .claim("picture", "https://lh3.googleusercontent.com/a/photo");
    }

    @Test
    @DisplayName("Valid RS256 Google ID token with https://accounts.google.com issuer succeeds")
    void validTokenSucceeds() throws Exception {
        NimbusGoogleIdTokenVerifier verifier = createVerifier(List.of(CLIENT_ID));
        String token = signToken(baseClaims().build(), privateKey);

        GoogleUserClaims claims = verifier.verify(token);

        assertThat(claims.sub()).isEqualTo("google-sub-123");
        assertThat(claims.email()).isEqualTo("omar@gmail.com");
        assertThat(claims.emailVerified()).isTrue();
        assertThat(claims.givenName()).isEqualTo("Omar");
        assertThat(claims.familyName()).isEqualTo("Ahmed");
        assertThat(claims.pictureUrl()).isEqualTo("https://lh3.googleusercontent.com/a/photo");
    }

    @Test
    @DisplayName("Valid RS256 Google ID token with accounts.google.com issuer succeeds")
    void alternateGoogleIssuerSucceeds() throws Exception {
        NimbusGoogleIdTokenVerifier verifier = createVerifier(List.of(CLIENT_ID));
        String token = signToken(baseClaims().issuer("accounts.google.com").build(), privateKey);

        GoogleUserClaims claims = verifier.verify(token);
        assertThat(claims.sub()).isEqualTo("google-sub-123");
    }

    @Test
    @DisplayName("Expired Google ID token is rejected with 401 INVALID_GOOGLE_TOKEN")
    void expiredTokenRejected() throws Exception {
        NimbusGoogleIdTokenVerifier verifier = createVerifier(List.of(CLIENT_ID));
        Instant past = Instant.now().minusSeconds(600);
        String token = signToken(
                baseClaims().issueTime(Date.from(past.minusSeconds(60))).expirationTime(Date.from(past)).build(),
                privateKey
        );

        assertThatThrownBy(() -> verifier.verify(token))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
                    assertThat(apiEx.getCode()).isEqualTo("INVALID_GOOGLE_TOKEN");
                });
    }

    @Test
    @DisplayName("Token with wrong audience is rejected with 401 INVALID_GOOGLE_TOKEN")
    void wrongAudienceRejected() throws Exception {
        NimbusGoogleIdTokenVerifier verifier = createVerifier(List.of(CLIENT_ID));
        String token = signToken(baseClaims().audience("other-client.apps.googleusercontent.com").build(), privateKey);

        assertThatThrownBy(() -> verifier.verify(token))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("INVALID_GOOGLE_TOKEN");
    }

    @Test
    @DisplayName("Token with untrusted issuer is rejected with 401 INVALID_GOOGLE_TOKEN")
    void wrongIssuerRejected() throws Exception {
        NimbusGoogleIdTokenVerifier verifier = createVerifier(List.of(CLIENT_ID));
        String token = signToken(baseClaims().issuer("https://evil.example.com").build(), privateKey);

        assertThatThrownBy(() -> verifier.verify(token))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("INVALID_GOOGLE_TOKEN");
    }

    @Test
    @DisplayName("Token signed by untrusted key is rejected with 401 INVALID_GOOGLE_TOKEN")
    void untrustedSignatureRejected() throws Exception {
        NimbusGoogleIdTokenVerifier verifier = createVerifier(List.of(CLIENT_ID));
        String token = signToken(baseClaims().build(), otherPrivateKey);

        assertThatThrownBy(() -> verifier.verify(token))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("INVALID_GOOGLE_TOKEN");
    }

    @Test
    @DisplayName("Token with email_verified=false is rejected with 401 INVALID_GOOGLE_TOKEN")
    void unverifiedEmailRejected() throws Exception {
        NimbusGoogleIdTokenVerifier verifier = createVerifier(List.of(CLIENT_ID));
        String token = signToken(baseClaims().claim("email_verified", false).build(), privateKey);

        assertThatThrownBy(() -> verifier.verify(token))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("INVALID_GOOGLE_TOKEN");
    }

    @Test
    @DisplayName("Token missing email or sub is rejected with 401 INVALID_GOOGLE_TOKEN")
    void missingSubOrEmailRejected() throws Exception {
        NimbusGoogleIdTokenVerifier verifier = createVerifier(List.of(CLIENT_ID));
        String token = signToken(baseClaims().claim("email", "").build(), privateKey);

        assertThatThrownBy(() -> verifier.verify(token))
                .isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("INVALID_GOOGLE_TOKEN");
    }

    @Test
    @DisplayName("Empty clientIds fails closed with 503 GOOGLE_AUTH_NOT_CONFIGURED")
    void emptyClientIdsFailsClosed() {
        NimbusGoogleIdTokenVerifier verifier = createVerifier(List.of());

        assertThatThrownBy(() -> verifier.verify("any-token"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(apiEx.getCode()).isEqualTo("GOOGLE_AUTH_NOT_CONFIGURED");
                });
    }
}
