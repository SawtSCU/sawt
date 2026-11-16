package com.sawt.auth;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Represents a stateful, single-use opaque refresh token stored in {@code refresh_tokens}.
 * Tokens are persisted only as SHA-256 hashes, bound to a device, and grouped by
 * {@code family_id} so replaying a rotated token revokes the entire session family.
 */
@Entity
@Table(name = "refresh_tokens")
class RefreshToken {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "device_id", nullable = false, updatable = false)
    private UUID deviceId;

    @Column(name = "token_hash", nullable = false, unique = true, length = 64)
    private String tokenHash;

    @Column(name = "family_id", nullable = false, updatable = false)
    private UUID familyId;

    @Column(name = "replaced_by_id")
    private UUID replacedById;

    @Column(name = "issued_at", nullable = false, updatable = false)
    private Instant issuedAt;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    protected RefreshToken() {}

    RefreshToken(
            UUID id,
            UUID userId,
            UUID deviceId,
            String tokenHash,
            UUID familyId,
            Instant issuedAt,
            Instant expiresAt
    ) {
        this.id = id;
        this.userId = userId;
        this.deviceId = deviceId;
        this.tokenHash = tokenHash;
        this.familyId = familyId;
        this.issuedAt = issuedAt;
        this.expiresAt = expiresAt;
    }

    void markRotated(UUID newTokenId, Instant now) {
        this.revokedAt = now;
        this.replacedById = newTokenId;
    }

    void revoke(Instant now) {
        if (this.revokedAt == null) {
            this.revokedAt = now;
        }
    }

    boolean isRevoked() {
        return revokedAt != null;
    }

    boolean isExpired(Instant now) {
        return !expiresAt.isAfter(now);
    }

    UUID getId() { return id; }
    UUID getUserId() { return userId; }
    UUID getDeviceId() { return deviceId; }
    String getTokenHash() { return tokenHash; }
    UUID getFamilyId() { return familyId; }
    UUID getReplacedById() { return replacedById; }
    Instant getExpiresAt() { return expiresAt; }
    Instant getRevokedAt() { return revokedAt; }
}
