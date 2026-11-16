package com.sawt.common.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Spring Security configuration configuring the primary {@link PasswordEncoder} bean.
 * <p>
 * Employs Argon2id, the state-of-the-art memory-hard password hashing function recommended by OWASP,
 * providing strong resistance against both GPU/ASIC hardware brute-force attacks and side-channel timing attacks.
 */
@Configuration
public class PasswordEncoderConfig {

    /** Salt length in bytes (128 bits of entropy per password hash). */
    private static final int SALT_LENGTH_BYTES = 16;

    /** Output hash digest length in bytes (256 bits). */
    private static final int HASH_LENGTH_BYTES = 32;

    /** Single-threaded execution per hash calculation to control CPU allocation. */
    private static final int PARALLELISM = 1;

    /** Memory cost set to 64 MB (65,536 KiB) to defeat GPU/ASIC password cracking clusters. */
    private static final int MEMORY_KIB = 65536;

    /** Number of sequential time cost iterations. */
    private static final int ITERATIONS = 3;

    /**
     * Declares the Argon2id password encoder configured with secure production parameters.
     *
     * @return thread-safe {@link PasswordEncoder} instance
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new Argon2PasswordEncoder(
            SALT_LENGTH_BYTES,
            HASH_LENGTH_BYTES,
            PARALLELISM,
            MEMORY_KIB,
            ITERATIONS
        );
    }
}
