package com.sawt.user;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Spring Data JPA repository for managing {@link User} entity persistence and credential queries.
 */
interface UserRepository extends JpaRepository<User, UUID> {

    /**
     * Finds a user by normalized email address, ignoring case differences.
     *
     * @param email normalized email address
     * @return optional containing the user if found
     */
    Optional<User> findByEmailIgnoreCase(String email);

    /**
     * Checks whether any user account exists with the given email address.
     *
     * @param email normalized email address
     * @return {@code true} if an account exists with this email, {@code false} otherwise
     */
    boolean existsByEmailIgnoreCase(String email);

    /**
     * Finds a user by their Google OIDC subject identifier ({@code sub}).
     *
     * @param googleSub Google subject identifier
     * @return optional containing the user if found
     */
    Optional<User> findByGoogleSub(String googleSub);

    /**
     * Checks whether the given user exists and has {@code status = ACTIVE}.
     */
    @Query("select count(u) > 0 from User u where u.id = :userId and u.status = com.sawt.user.dto.UserStatus.ACTIVE")
    boolean isActive(@Param("userId") UUID userId);

    /**
     * Locks and returns up to {@code batchSize} user IDs whose grace period has expired.
     * Uses {@code FOR UPDATE SKIP LOCKED} so concurrent purge workers never claim the same row.
     */
    @Query(value = """
            SELECT id FROM users
             WHERE status = 'PENDING_DELETION'
               AND delete_after <= :now
             ORDER BY delete_after
             LIMIT :batchSize
               FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<UUID> lockDuePendingDeletionUserIds(@Param("now") Instant now, @Param("batchSize") int batchSize);
}
