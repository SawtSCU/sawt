package com.sawt.auth;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface OneTimeTokenRepository extends JpaRepository<OneTimeToken, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM OneTimeToken t WHERE t.tokenHash = :tokenHash AND t.type = :type")
    Optional<OneTimeToken> findByTokenHashAndTypeForUpdate(
            @Param("tokenHash") String tokenHash,
            @Param("type") String type
    );

    @Modifying
    @Query("UPDATE OneTimeToken t SET t.usedAt = :now WHERE t.userId = :userId AND t.type = :type AND t.usedAt IS NULL")
    int markAllUsedByUserIdAndType(
            @Param("userId") UUID userId,
            @Param("type") String type,
            @Param("now") Instant now
    );
}
