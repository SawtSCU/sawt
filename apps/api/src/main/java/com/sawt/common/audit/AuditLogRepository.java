package com.sawt.common.audit;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

interface AuditLogRepository extends JpaRepository<AuditLog, Long> {
    List<AuditLog> findByUserIdOrderByCreatedAtDesc(UUID userId);

    List<AuditLog> findByEventTypeOrderByCreatedAtDesc(String eventType);

    @Query("select a.id from AuditLog a where a.createdAt < :cutoff order by a.createdAt asc")
    List<Long> findIdsBefore(@Param("cutoff") Instant cutoff, Pageable pageable);

    @Modifying
    @Query("delete from AuditLog a where a.id in :ids")
    int deleteByIdIn(@Param("ids") List<Long> ids);
}
