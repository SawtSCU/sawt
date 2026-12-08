package com.sawt.sync;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

interface EmergencyContactRepository extends JpaRepository<EmergencyContact, UUID> {
    long countByUserIdAndDeletedAtIsNull(UUID userId);
}
