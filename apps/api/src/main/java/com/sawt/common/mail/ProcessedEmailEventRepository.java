package com.sawt.common.mail;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Spring Data JPA repository backing cross-instance deduplication for {@link EmailNotificationConsumer}.
 */
interface ProcessedEmailEventRepository extends JpaRepository<ProcessedEmailEvent, UUID> {

    /**
     * Atomically claims an event ID for processing across all application instances.
     * Commits in its own short transaction before external SMTP I/O begins so DB connections are not held open.
     *
     * @param eventId unique identifier of the notification event
     * @param processedAt timestamp recorded when claiming the event
     * @return {@code 1} if this caller won the claim, {@code 0} if the event was already claimed
     */
    @Modifying
    @Transactional
    @Query(value = """
            INSERT INTO processed_email_events (event_id, processed_at)
            VALUES (:eventId, :processedAt)
            ON CONFLICT (event_id) DO NOTHING
            """, nativeQuery = true)
    int claim(@Param("eventId") UUID eventId, @Param("processedAt") Instant processedAt);

    /**
     * Releases a previously claimed event ID so a failed delivery can be retried or replayed from the DLQ.
     *
     * @param eventId unique identifier of the notification event
     * @return number of deleted rows ({@code 0} or {@code 1})
     */
    @Modifying
    @Transactional
    @Query("delete from ProcessedEmailEvent e where e.eventId = :eventId")
    int release(@Param("eventId") UUID eventId);

    /**
     * Purges processed event records older than the specified cutoff timestamp.
     *
     * @param cutoff oldest timestamp to retain
     * @return number of deleted records
     */
    @Modifying
    @Query("delete from ProcessedEmailEvent e where e.processedAt < :cutoff")
    int purgeBefore(@Param("cutoff") Instant cutoff);
}
