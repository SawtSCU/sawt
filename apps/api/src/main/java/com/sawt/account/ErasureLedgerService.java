package com.sawt.account;

import com.sawt.common.audit.AuditEventType;
import com.sawt.common.audit.AuditService;
import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.NotificationType;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Isolated {@code REQUIRES_NEW} transaction boundary for updating the {@code erasure_requests}
 * deletion ledger so state transitions commit independently of step failures or outer rollbacks.
 */
@Service
@RequiredArgsConstructor
class ErasureLedgerService {

    private final ErasureRequestRepository erasureRequestRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    Optional<UUID> markInProgress(UUID erasureRequestId, Instant now) {
        return erasureRequestRepository.findById(erasureRequestId)
                .map(req -> {
                    req.markInProgress(now);
                    erasureRequestRepository.saveAndFlush(req);
                    return req.getUserRef();
                });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void markCompletedAndNotify(
            UUID erasureRequestId,
            Map<String, String> stepResults,
            String emailSnapshot,
            String localeSnapshot,
            Instant now
    ) {
        erasureRequestRepository.findById(erasureRequestId).ifPresent(req -> {
            req.markCompleted(stepResults, now);
            erasureRequestRepository.saveAndFlush(req);

            auditService.log(
                    AuditEventType.ACCOUNT_ERASED,
                    null,
                    Map.of("erasure_request_id", erasureRequestId.toString())
            );

            if (emailSnapshot != null && !emailSnapshot.isBlank()) {
                eventPublisher.publishEvent(NotificationRequested.of(
                        NotificationType.ACCOUNT_DELETION_COMPLETED,
                        emailSnapshot,
                        localeSnapshot,
                        Map.of()
                ));
            }
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void markFailed(UUID erasureRequestId, Map<String, String> stepResults, String failureReason) {
        erasureRequestRepository.findById(erasureRequestId).ifPresent(req -> {
            req.markFailed(stepResults, failureReason);
            erasureRequestRepository.saveAndFlush(req);
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    Optional<UUID> findOrEnsureActiveRequestId(UUID userId, Instant fallbackDeleteAfter, Instant now) {
        return Optional.of(erasureRequestRepository.findActiveByUserRef(userId)
                .map(ErasureRequest::getId)
                .orElseGet(() -> {
                    ErasureRequest created = ErasureRequest.schedule(
                            userId,
                            ErasureActor.USER,
                            fallbackDeleteAfter != null ? fallbackDeleteAfter : now,
                            now
                    );
                    return erasureRequestRepository.saveAndFlush(created).getId();
                }));
    }
}
