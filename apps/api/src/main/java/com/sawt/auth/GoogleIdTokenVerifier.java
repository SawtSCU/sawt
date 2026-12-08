package com.sawt.auth;

/**
 * Verifies a Google OIDC ID token obtained by a mobile client and extracts its identity claims.
 */
public interface GoogleIdTokenVerifier {

    /**
     * Cryptographically validates the given Google ID token and returns the verified user claims.
     *
     * @param idToken raw Google OIDC ID token JWT
     * @return verified claims from the token
     */
    GoogleUserClaims verify(String idToken);
}
