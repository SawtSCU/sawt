package com.sawt.account;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface ErasureRequestRepository extends JpaRepository<ErasureRequest, UUID> {

    @Query("""
            select r from ErasureRequest r
             where r.userRef = :userRef
               and r.status in (com.sawt.account.ErasureRequestStatus.SCHEDULED,
                                com.sawt.account.ErasureRequestStatus.IN_PROGRESS)
            """)
    Optional<ErasureRequest> findActiveByUserRef(@Param("userRef") UUID userRef);

    @Query(value = """
            SELECT id FROM erasure_requests
             WHERE status = 'FAILED'
                OR (status = 'IN_PROGRESS' AND (started_at IS NULL OR started_at <= :staleCutoff))
             ORDER BY requested_at
             LIMIT :batchSize
               FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<UUID> lockRetryableBatch(@Param("staleCutoff") Instant staleCutoff, @Param("batchSize") int batchSize);
}
