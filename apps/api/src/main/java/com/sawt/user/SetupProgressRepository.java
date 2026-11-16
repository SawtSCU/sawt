package com.sawt.user;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/**
 * Spring Data JPA repository for managing {@link SetupProgress} entity persistence.
 */
interface SetupProgressRepository extends JpaRepository<SetupProgress, UUID> {
}
