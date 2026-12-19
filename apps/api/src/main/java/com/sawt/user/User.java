package com.sawt.user;

import com.sawt.user.dto.UserStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * Core authentication identity entity mapped to {@code users}.
 * Holds login credentials (Argon2id password hash, optional deferred Google {@code sub}),
 * email verification status, and lifecycle timestamps.
 */
@Entity
@Table(name = "users")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class User {

    @Getter(AccessLevel.PACKAGE)
    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "email", nullable = false, unique = true, length = 254)
    private String email;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "password_hash", length = 255)
    private String passwordHash;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "google_sub", length = 255)
    private String googleSub;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "email_verified", nullable = false)
    private boolean emailVerified = false;

    @Column(name = "email_verified_at")
    private Instant emailVerifiedAt;

    @Getter(AccessLevel.PACKAGE)
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private UserStatus status = UserStatus.ACTIVE;

    @Getter(AccessLevel.PACKAGE)
    @Column(name = "delete_after")
    private Instant deleteAfter;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    User(UUID id, String email, String passwordHash) {
        Instant now = Instant.now();
        this.id = id;
        this.email = email;
        this.passwordHash = passwordHash;
        this.emailVerified = false;
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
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

    /**
     * Links a verified Google {@code sub} to this user account.
     * If the email was not yet verified, marks it verified and clears any unverified
     * password hash to prevent account pre-hijacking.
     */
    void linkGoogleAccount(String googleSub, Instant now) {
        this.googleSub = googleSub;
        if (!this.emailVerified) {
            this.emailVerified = true;
            this.emailVerifiedAt = now;
            this.passwordHash = null;
        }
    }

    /**
     * Transitions the account to {@link UserStatus#PENDING_DELETION} with the given grace-period deadline.
     */
    void scheduleDeletion(Instant deleteAfter) {
        this.status = UserStatus.PENDING_DELETION;
        this.deleteAfter = deleteAfter;
    }

    /**
     * Restores the account from {@link UserStatus#PENDING_DELETION} back to {@link UserStatus#ACTIVE}.
     */
    void cancelDeletion() {
        this.status = UserStatus.ACTIVE;
        this.deleteAfter = null;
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
