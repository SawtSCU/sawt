package com.sawt.user;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/**
 * Spring Data JPA repository for managing registered client {@link Device} entities.
 */
interface DeviceRepository extends JpaRepository<Device, UUID> {

    /**
     * Finds a device record uniquely identified by user UUID and client-provided device UUID.
     *
     * @param userId user account owner UUID
     * @param deviceId client-side hardware/installation UUID
     * @return optional containing the device record if previously registered
     */
    Optional<Device> findByUserIdAndDeviceId(UUID userId, UUID deviceId);
}
