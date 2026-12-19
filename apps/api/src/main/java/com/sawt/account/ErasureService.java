package com.sawt.account;

import com.sawt.account.dto.CancelDeletionRequest;
import com.sawt.account.dto.DeleteAccountRequest;
import com.sawt.account.dto.DeleteAccountResponse;
import com.sawt.account.spi.ErasureStep;
import com.sawt.auth.GoogleIdTokenVerifier;
import com.sawt.auth.GoogleUserClaims;
import com.sawt.auth.TokenService;
import com.sawt.auth.dto.MessageResponse;
import com.sawt.common.audit.AuditEventType;
import com.sawt.common.audit.AuditService;
import com.sawt.common.exception.ApiException;
import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.NotificationType;
import com.sawt.common.notification.OutboxCancellationService;
import com.sawt.user.UserService;
import com.sawt.user.dto.UserAccountSnapshot;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Orchestrates the hybrid 30-day staged account deletion pipeline:
 * <ol>
 *   <li>Immediate deactivation + ledger append + session/outbox revocation on {@code DELETE /api/v1/users/me}.</li>
 *   <li>Grace-period cancellation via {@code POST /api/v1/auth/cancel-deletion} (password or Google ID token).</li>
 *   <li>Ordered idempotent {@link ErasureStep} execution by {@link AccountErasurePurgeJob}.</li>
 * </ol>
 */
@Slf4j
@Service
@EnableConfigurationProperties(ErasureProperties.class)
@RequiredArgsConstructor
public class ErasureService {

    private static final DateTimeFormatter EMAIL_DATE_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);

    private final UserService userService;
    private final TokenService tokenService;
    private final GoogleIdTokenVerifier googleIdTokenVerifier;
    private final PasswordEncoder passwordEncoder;
    private final OutboxCancellationService outboxCancellationService;
    private final ErasureRequestRepository erasureRequestRepository;
    private final ErasureLedgerService erasureLedgerService;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;
    private final ErasureProperties properties;
    private final List<ErasureStep> erasureSteps;

    /**
     * Schedules the authenticated user's account for permanent deletion after the configured
     * grace period, immediately revoking all refresh tokens and pending outbox notifications.
     */
    @Transactional
    public DeleteAccountResponse requestDeletion(UUID userId, DeleteAccountRequest request) {
        boolean hasPassword = isNotBlank(request.password());
        boolean hasGoogleToken = isNotBlank(request.googleIdToken());
        if (hasPassword == hasGoogleToken) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED",
                    "Provide exactly one of 'password' or 'googleIdToken'."
            );
        }

        UserAccountSnapshot account = userService.getAccountSnapshot(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Account not found."));

        if (account.isPendingDeletion()) {
            throw alreadyPendingException();
        }

        verifyStepUpReauth(account, request.password(), request.googleIdToken());

        Instant now = Instant.now();
        Instant deleteAfter = now.plus(properties.gracePeriod());

        userService.markPendingDeletion(userId, deleteAfter);
        ErasureRequest erasureRequest = ErasureRequest.schedule(userId, ErasureActor.USER, deleteAfter, now);
        try {
            erasureRequestRepository.saveAndFlush(erasureRequest);
        } catch (DataIntegrityViolationException ex) {
            throw alreadyPendingException();
        }

        tokenService.revokeAllForUser(userId);
        outboxCancellationService.cancelPendingForUser(userId);

        auditService.log(
                AuditEventType.ACCOUNT_ERASE_REQUESTED,
                userId,
                Map.of(
                        "erasure_request_id", erasureRequest.getId().toString(),
                        "delete_after", deleteAfter.toString()
                )
        );

        // Published with userId = null so outbox cancellation does not cancel this confirmation email
        eventPublisher.publishEvent(NotificationRequested.of(
                NotificationType.ACCOUNT_DELETION_SCHEDULED,
                account.email(),
                effectiveLocale(account.interfaceLanguage()),
                Map.of("deleteAfter", EMAIL_DATE_FORMAT.format(deleteAfter))
        ));

        return new DeleteAccountResponse("PENDING_DELETION", deleteAfter);
    }

    /**
     * Cancels a pending deletion request during the grace period after verifying either
     * {@code email + password} or {@code googleIdToken}.
     */
    @Transactional
    public MessageResponse cancelDeletion(CancelDeletionRequest request) {
        UserAccountSnapshot account = authenticateForCancellation(request);

        if (!account.isPendingDeletion()) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "ACCOUNT_NOT_PENDING_DELETION",
                    "This account is not scheduled for deletion."
            );
        }

        Instant now = Instant.now();
        if (account.deleteAfter() == null || !account.deleteAfter().isAfter(now)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "DELETION_GRACE_PERIOD_EXPIRED",
                    "The deletion grace period has already expired."
            );
        }

        ErasureRequest activeRequest = erasureRequestRepository.findActiveByUserRef(account.userId())
                .orElseThrow(() -> new ApiException(
                        HttpStatus.CONFLICT,
                        "ACCOUNT_NOT_PENDING_DELETION",
                        "No active deletion request found for this account."
                ));

        if (activeRequest.getStatus() == ErasureRequestStatus.IN_PROGRESS) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "DELETION_IN_PROGRESS",
                    "Account deletion is already in progress and can no longer be cancelled."
            );
        }

        activeRequest.markCancelled();
        erasureRequestRepository.saveAndFlush(activeRequest);
        userService.restoreFromPendingDeletion(account.userId());

        auditService.log(
                AuditEventType.ACCOUNT_ERASE_CANCELLED,
                account.userId(),
                Map.of("erasure_request_id", activeRequest.getId().toString())
        );

        return new MessageResponse("Account deletion cancelled. You can now sign in.");
    }

    /**
     * Executes all ordered {@link ErasureStep} beans for a single {@code erasure_requests} record.
     * Each ledger status transition commits in its own {@code REQUIRES_NEW} transaction so failures
     * are recorded cleanly and retried safely on the next purge run.
     */
    public void executePurgeForRequest(UUID erasureRequestId) {
        Instant now = Instant.now();
        Optional<UUID> userIdOpt = erasureLedgerService.markInProgress(erasureRequestId, now);
        if (userIdOpt.isEmpty()) {
            return;
        }
        UUID userId = userIdOpt.get();

        // Capture email and locale in memory before hard-delete; zero PII is persisted in erasure_requests
        Optional<UserAccountSnapshot> snapshotOpt = userService.getAccountSnapshot(userId);
        String emailSnapshot = snapshotOpt.map(UserAccountSnapshot::email).orElse(null);
        String localeSnapshot = snapshotOpt
                .map(s -> effectiveLocale(s.interfaceLanguage()))
                .orElse("en");

        Map<String, String> stepResults = new LinkedHashMap<>();
        try {
            for (ErasureStep step : erasureSteps) {
                step.execute(userId);
                stepResults.put(step.name(), "OK");
            }
            erasureLedgerService.markCompletedAndNotify(
                    erasureRequestId,
                    stepResults,
                    emailSnapshot,
                    localeSnapshot,
                    Instant.now()
            );
        } catch (RuntimeException ex) {
            String message = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            log.error("Account erasure failed for requestId={} userId={}: {}", erasureRequestId, userId, message, ex);
            erasureLedgerService.markFailed(erasureRequestId, stepResults, message);
        }
    }

    /**
     * Ensures a due {@code PENDING_DELETION} user has an active {@code erasure_requests} row and
     * runs its purge pipeline.
     */
    public void executePurgeForUser(UUID userId) {
        Instant now = Instant.now();
        Instant deleteAfter = userService.getAccountSnapshot(userId)
                .map(UserAccountSnapshot::deleteAfter)
                .orElse(now);
        erasureLedgerService.findOrEnsureActiveRequestId(userId, deleteAfter, now)
                .ifPresent(this::executePurgeForRequest);
    }

    private void verifyStepUpReauth(UserAccountSnapshot account, String password, String googleIdToken) {
        if (isNotBlank(password)) {
            if (account.passwordHash() == null || !passwordEncoder.matches(password, account.passwordHash())) {
                throw invalidCredentials();
            }
            return;
        }

        GoogleUserClaims claims = googleIdTokenVerifier.verify(googleIdToken);
        if (account.googleSub() == null || !account.googleSub().equals(claims.sub())) {
            throw invalidCredentials();
        }
    }

    private UserAccountSnapshot authenticateForCancellation(CancelDeletionRequest request) {
        boolean hasGoogleToken = isNotBlank(request.googleIdToken());
        boolean hasPasswordCreds = isNotBlank(request.email()) && isNotBlank(request.password());

        if (hasGoogleToken == hasPasswordCreds) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED",
                    "Provide either 'email' and 'password', or 'googleIdToken'."
            );
        }

        if (hasGoogleToken) {
            GoogleUserClaims claims = googleIdTokenVerifier.verify(request.googleIdToken());
            return userService.findAccountSnapshotByGoogleSub(claims.sub())
                    .orElseThrow(ErasureService::invalidCredentials);
        }

        UserAccountSnapshot account = userService.findAccountSnapshotByEmail(request.email())
                .orElseThrow(ErasureService::invalidCredentials);
        if (account.passwordHash() == null || !passwordEncoder.matches(request.password(), account.passwordHash())) {
            throw invalidCredentials();
        }
        return account;
    }

    private static String effectiveLocale(String interfaceLanguage) {
        return (interfaceLanguage == null || interfaceLanguage.isBlank()) ? "en" : interfaceLanguage;
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static ApiException invalidCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid credentials.");
    }

    private static ApiException alreadyPendingException() {
        return new ApiException(
                HttpStatus.CONFLICT,
                "DELETION_ALREADY_PENDING",
                "An account deletion request is already pending for this user."
        );
    }
}
