package com.sawt.user;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/**
 * Spring Data JPA repository for managing {@link UserProfile} entity persistence.
 */
interface UserProfileRepository extends JpaRepository<UserProfile, UUID> {
}
