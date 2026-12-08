package com.sawt.user;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.Instant;
import java.util.UUID;

/**
 * Core authentication identity entity mapped to {@code users}.
 * Holds login credentials (Argon2id password hash, optional deferred Google {@code sub}),
 * email verification status, and JPA-audited timestamps.
 */
@Entity
@Table(name = "users")
@EntityListeners(AuditingEntityListener.class)
class User {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "email", nullable = false, unique = true, length = 254)
    private String email;

    @Column(name = "password_hash", length = 255)
    private String passwordHash;

    @Column(name = "google_sub", length = 255)
    private String googleSub;

    @Column(name = "email_verified", nullable = false)
    private boolean emailVerified =false;

    @Column(name = "email_verified_at")
    private Instant emailVerifiedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    @CreatedDate
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    @LastModifiedDate
    private Instant updatedAt;

    protected User() {}

    User(UUID id, String email, String passwordHash) {
        Instant now = Instant.now();
        this.id = id;
        this.email = email;
        this.passwordHash = passwordHash;
        this.emailVerified = false;
        this.createdAt = now;
        this.updatedAt = now;
    }

    /**
     * Creates a Google-authenticated user with a verified email and no local password hash.
     */
    static User createGoogleUser(UUID id, String email, String googleSub, Instant now) {
        User user = new User();
        user.id = id;
        user.email = email;
        user.passwordHash = null;
        user.googleSub = googleSub;
        user.emailVerified = true;
        user.emailVerifiedAt = now;
        user.createdAt = now;
        user.updatedAt = now;
        return user;
    }

    UUID getId() { return id; }
    String getEmail() { return email; }
    String getPasswordHash() { return passwordHash; }
    String getGoogleSub() { return googleSub; }
    boolean isEmailVerified() { return emailVerified; }

    /**
     * Links a verified Google {@code sub} to this user account.
     * If the email was not yet verified, marks it verified and optionally clears any unverified
     * password hash to prevent account pre-hijacking.
     */
    void linkGoogleAccount(String googleSub, Instant now, boolean clearUnverifiedPassword) {
        this.googleSub = googleSub;
        if (!this.emailVerified) {
            this.emailVerified = true;
            this.emailVerifiedAt = now;
            if (clearUnverifiedPassword) {
                this.passwordHash = null;
            }
        }
    }

    /**
     * Marks the user's email address as verified, recording the verification timestamp.
     *
     * @param now timestamp when email verification was completed
     */
    void markEmailVerified(Instant now) {
        this.emailVerified = true;
        this.emailVerifiedAt = now;
    }

    /**
     * Updates the Argon2id password hash upon password change or reset.
     *
     * @param newPasswordHash encoded password hash
     */
    void updatePasswordHash(String newPasswordHash) {
        this.passwordHash = newPasswordHash;
    }
}
