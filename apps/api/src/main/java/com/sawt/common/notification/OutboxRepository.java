package com.sawt.common.notification;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

interface OutboxRepository extends JpaRepository<OutboxEntry, UUID> {

    @Query(value = """
            SELECT * FROM event_outbox
            WHERE status = 'PENDING' AND next_attempt_at <= :now
            ORDER BY created_at
            LIMIT :batch
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<OutboxEntry> lockDueBatch(@Param("now") Instant now, @Param("batch") int batch);

    @Modifying
    @Query("delete from OutboxEntry e where e.status = 'SENT' and e.sentAt < :cutoff")
    int purgeSent(@Param("cutoff") Instant cutoff);

    @Modifying
    @Query("delete from OutboxEntry e where e.status = 'DEAD' and e.createdAt < :cutoff")
    int purgeDead(@Param("cutoff") Instant cutoff);
}
