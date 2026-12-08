package com.sawt.common.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private JwtService jwtService;
    private JwtDecoder jwtDecoder;

    @BeforeEach
    void setup() {
        JwtProperties props = new JwtProperties("sawt-api", "sawt-clients", 900, null, null, true, List.of());
        jwtService = new JwtService(props);
        jwtDecoder = jwtService.jwtDecoder();
    }

    @Test
    @DisplayName("Should mint valid RS256 token with kid header and decode expected claims")
    void shouldMintAndDecodeToken() throws Exception {
        UUID userId = UUID.randomUUID();
        String token = jwtService.issueAccessToken(userId);

        assertThat(token).isNotBlank();

        Jwt jwt = jwtDecoder.decode(token);
        assertThat(jwt.getSubject()).isEqualTo(userId.toString());
        assertThat(jwt.getClaims().get(JwtClaimNames.ISS)).isEqualTo("sawt-api");
        assertThat(jwt.getAudience()).contains("sawt-clients");
        assertThat(jwt.getHeaders()).containsEntry("alg", "RS256");
        assertThat(jwt.getHeaders()).containsEntry("typ", "JWT");
        assertThat(jwt.getHeaders().get("kid")).asString().isNotBlank();

        // Simulate PowerSync verifying using only the published public JWKS
        JWKSet jwkSet = JWKSet.parse(jwtService.publicJwkSet());
        assertThat(jwkSet.getKeys()).hasSize(1);
        JWK publishedJwk = jwkSet.getKeyByKeyId(jwt.getHeaders().get("kid").toString());
        assertThat(publishedJwk).isNotNull();
        assertThat(publishedJwk.isPrivate()).isFalse();

        SignedJWT parsed = SignedJWT.parse(token);
        assertThat(parsed.verify(new RSASSAVerifier((RSAKey) publishedJwk))).isTrue();
    }

    @Test
    @DisplayName("Should reject token when signature is altered")
    void shouldRejectTamperedToken() {
        UUID userId = UUID.randomUUID();
        String token = jwtService.issueAccessToken(userId);
        String tampered = token.substring(0, token.length() - 4) + "AAAA";

        assertThatThrownBy(() -> jwtDecoder.decode(tampered))
                .isInstanceOf(JwtException.class);
    }

    @Test
    @DisplayName("Should reject HS256 algorithm-confusion and alg=none tokens")
    void shouldRejectAlgorithmConfusionAndUnsecuredTokens() throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(UUID.randomUUID().toString())
                .issuer("sawt-api")
                .audience("sawt-clients")
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .build();

        // Attempt HS256 using public key bytes as HMAC secret
        JWKSet jwkSet = JWKSet.parse(jwtService.publicJwkSet());
        RSAPublicKey pubKey = ((RSAKey) jwkSet.getKeys().getFirst()).toRSAPublicKey();
        byte[] fakeSecret = new byte[Math.max(32, pubKey.getEncoded().length)];
        System.arraycopy(pubKey.getEncoded(), 0, fakeSecret, 0, pubKey.getEncoded().length);

        SignedJWT hs256Jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        hs256Jwt.sign(new MACSigner(fakeSecret));

        assertThatThrownBy(() -> jwtDecoder.decode(hs256Jwt.serialize()))
                .isInstanceOf(JwtException.class);

        String plainJwt = new PlainJWT(claims).serialize();
        assertThatThrownBy(() -> jwtDecoder.decode(plainJwt))
                .isInstanceOf(JwtException.class);
    }

    @Test
    @DisplayName("Should reject token signed by an untrusted RSA keypair")
    void shouldRejectWrongKeyToken() throws Exception {
        KeyPair otherPair = generateRsaKeyPair(2048);
        Instant now = Instant.now();
        SignedJWT foreignJwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("foreign-kid").build(),
                new JWTClaimsSet.Builder()
                        .subject(UUID.randomUUID().toString())
                        .issuer("sawt-api")
                        .audience("sawt-clients")
                        .issueTime(Date.from(now))
                        .expirationTime(Date.from(now.plusSeconds(300)))
                        .build()
        );
        foreignJwt.sign(new RSASSASigner(otherPair.getPrivate()));

        assertThatThrownBy(() -> jwtDecoder.decode(foreignJwt.serialize()))
                .isInstanceOf(JwtException.class);
    }

    @Test
    @DisplayName("Should support zero-downtime key rotation via previousPublicKeys")
    void shouldSupportZeroDowntimeKeyRotation() {
        KeyPair keyA = generateRsaKeyPair(2048);
        KeyPair keyB = generateRsaKeyPair(2048);

        JwtService serviceA = new JwtService(new JwtProperties(
                "sawt-api", "sawt-clients", 900, "kid-a", toPkcs8Pem(keyA), false, List.of()
        ));
        UUID userId = UUID.randomUUID();
        String tokenFromA = serviceA.issueAccessToken(userId);

        JwtService serviceB = new JwtService(new JwtProperties(
                "sawt-api", "sawt-clients", 900, "kid-b", toPkcs8Pem(keyB), false,
                List.of(new JwtProperties.PreviousPublicKey("kid-a", toSpkiPem(keyA)))
        ));

        Map<String, Object> jwks = serviceB.publicJwkSet();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> keys = (List<Map<String, Object>>) jwks.get("keys");
        assertThat(keys).extracting(k -> k.get("kid")).containsExactly("kid-b", "kid-a");

        JwtDecoder decoderB = serviceB.jwtDecoder();
        Jwt decodedOld = decoderB.decode(tokenFromA);
        assertThat(decodedOld.getSubject()).isEqualTo(userId.toString());
        assertThat(decodedOld.getHeaders()).containsEntry("kid", "kid-a");

        String tokenFromB = serviceB.issueAccessToken(userId);
        Jwt decodedNew = decoderB.decode(tokenFromB);
        assertThat(decodedNew.getHeaders()).containsEntry("kid", "kid-b");
    }

    @Test
    @DisplayName("Should load PKCS#8 key from single-line escaped PEM, base64 PEM, and file: resource")
    void shouldSupportAllKeyFormats(@TempDir Path tempDir) throws Exception {
        KeyPair pair = generateRsaKeyPair(2048);
        String pem = toPkcs8Pem(pair);
        String escapedSingleLine = pem.replace("\n", "\\n");
        String base64Pem = Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.UTF_8));
        Path pemFile = tempDir.resolve("jwt-private.pem");
        Files.writeString(pemFile, pem);

        for (String keyFormat : List.of(escapedSingleLine, base64Pem, "file:" + pemFile.toAbsolutePath())) {
            JwtService service = new JwtService(new JwtProperties(
                    "sawt-api", "sawt-clients", 900, null, keyFormat, false, List.of()
            ));
            String token = service.issueAccessToken(UUID.randomUUID());
            assertThat(service.jwtDecoder().decode(token).getHeaders()).containsEntry("alg", "RS256");
        }
    }

    @Test
    @DisplayName("Should fail fast on missing key (when ephemeral disabled), weak key, or duplicate kid")
    void shouldFailFastOnInvalidKeyConfig() {
        assertThatThrownBy(() -> new JwtProperties("sawt-api", "sawt-clients", 900, null, null, false, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sawt.jwt.private-key");

        KeyPair weakKey = generateRsaKeyPair(1024);
        assertThatThrownBy(() -> new JwtService(new JwtProperties(
                "sawt-api", "sawt-clients", 900, null, toPkcs8Pem(weakKey), false, List.of()
        )))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("2048");

        KeyPair keyA = generateRsaKeyPair(2048);
        KeyPair keyB = generateRsaKeyPair(2048);
        assertThatThrownBy(() -> new JwtService(new JwtProperties(
                "sawt-api", "sawt-clients", 900, "same-kid", toPkcs8Pem(keyA), false,
                List.of(new JwtProperties.PreviousPublicKey("same-kid", toSpkiPem(keyB)))
        )))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate JWT key ID");
    }

    private static KeyPair generateRsaKeyPair(int bits) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(bits);
            return generator.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String toPkcs8Pem(KeyPair pair) {
        String b64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(pair.getPrivate().getEncoded());
        return "-----BEGIN PRIVATE KEY-----\n" + b64 + "\n-----END PRIVATE KEY-----\n";
    }

    private static String toSpkiPem(KeyPair pair) {
        String b64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(pair.getPublic().getEncoded());
        return "-----BEGIN PUBLIC KEY-----\n" + b64 + "\n-----END PUBLIC KEY-----\n";
    }
}
