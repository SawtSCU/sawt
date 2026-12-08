package com.sawt.user;

import org.springframework.data.jpa.repository.JpaRepository;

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
}
