package com.sawt.common.notification;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Spring Data JPA repository for managing {@link OutboxEntry} persistence and concurrent relay polling.
 */
interface OutboxRepository extends JpaRepository<OutboxEntry, UUID> {

    /**
     * Retrieves and locks a batch of pending outbox entries eligible for dispatch.
     * <p>
     * Utilizes PostgreSQL {@code FOR UPDATE SKIP LOCKED} to allow multiple application instances
     * or concurrent relay threads to drain the outbox simultaneously without lock contention,
     * serial deadlocks, or duplicate processing.
     *
     * @param now current timestamp to filter records where {@code next_attempt_at <= now}
     * @param batch maximum number of rows to lock and return
     * @return list of locked {@link OutboxEntry} entities
     */
    @Query(value = """
            SELECT * FROM event_outbox
            WHERE status = 'PENDING' AND next_attempt_at <= :now
            ORDER BY created_at
            LIMIT :batch
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<OutboxEntry> lockDueBatch(@Param("now") Instant now, @Param("batch") int batch);

    /**
     * Purges successfully sent outbox entries older than the specified cutoff timestamp.
     *
     * @param cutoff oldest sent timestamp to retain
     * @return number of deleted records
     */
    @Modifying
    @Query("delete from OutboxEntry e where e.status = 'SENT' and e.sentAt < :cutoff")
    int purgeSent(@Param("cutoff") Instant cutoff);

    /**
     * Purges exhausted dead outbox entries older than the specified cutoff timestamp.
     *
     * @param cutoff oldest created timestamp to retain
     * @return number of deleted records
     */
    @Modifying
    @Query("delete from OutboxEntry e where e.status = 'DEAD' and e.createdAt < :cutoff")
    int purgeDead(@Param("cutoff") Instant cutoff);

    /**
     * Cancels all still-pending outbox entries belonging to the given user by transitioning
     * them to {@code DEAD} and nulling their JSON payload to remove any pending PII.
     */
    @Modifying
    @Query("""
            update OutboxEntry e
               set e.status = 'DEAD',
                   e.payload = null,
                   e.lastError = 'Cancelled due to account deletion'
             where e.userId = :userId
               and e.status = 'PENDING'
            """)
    int cancelPendingForUser(@Param("userId") UUID userId);
}
