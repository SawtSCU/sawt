package com.sawt.sync;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

interface EmergencyConfigRepository extends JpaRepository<EmergencyConfig, UUID> {
}
