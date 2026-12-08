package com.sawt.sync;

import com.sawt.common.exception.ApiException;
import com.sawt.sync.dto.SyncOperation;
import com.sawt.sync.dto.SyncOperationResult;
import com.sawt.sync.dto.SyncResultStatus;
import com.sawt.sync.dto.SyncUploadRequest;
import com.sawt.sync.dto.SyncUploadResponse;
import com.sawt.user.UserService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Public service of the {@code com.sawt.sync} vertical slice.
 * Processes atomic PowerSync upload batches with user/device ownership checks,
 * clock-skew clamping, intra-batch deduplication, and whole-row LWW resolution.
 */
@Service
public class SyncUploadService {

    static final int MAX_OPERATIONS_PER_BATCH = 100;

    private final UserService userService;
    private final LwwResolver lwwResolver;
    private final Map<String, SyncEntityHandler> handlersByEntity;

    SyncUploadService(
            UserService userService,
            LwwResolver lwwResolver,
            List<SyncEntityHandler> handlers
    ) {
        this.userService = userService;
        this.lwwResolver = lwwResolver;
        this.handlersByEntity = handlers.stream()
                .collect(Collectors.toUnmodifiableMap(SyncEntityHandler::entityName, Function.identity()));
    }

    /**
     * Applies a batch of offline client mutations atomically in a single transaction.
     *
     * @param userId authenticated user UUID from the verified JWT {@code sub} claim
     * @param request validated upload batch payload
     * @return per-deduplicated-record LWW outcome ({@code APPLIED} or {@code STALE})
     */
    @Transactional
    public SyncUploadResponse upload(UUID userId, SyncUploadRequest request) {
        if (request.operations().size() > MAX_OPERATIONS_PER_BATCH) {
            throw new ApiException(
                    HttpStatus.CONTENT_TOO_LARGE,
                    "SYNC_BATCH_TOO_LARGE",
                    "Sync upload batch exceeds the maximum of " + MAX_OPERATIONS_PER_BATCH + " operations."
            );
        }

        // Guard against still-valid JWTs whose user row was erased via DELETE /api/v1/users/me
        if (!userService.userExists(userId)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "User account no longer exists.");
        }

        if (!userService.ownsDevice(userId, request.deviceId())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Device is not registered to this user.");
        }

        Instant serverNow = Instant.now();
        Map<EntityRecordKey, PendingOp> deduplicated = new LinkedHashMap<>();

        for (SyncOperation op : request.operations()) {
            SyncEntityHandler handler = handlersByEntity.get(op.entity());
            if (handler == null) {
                throw new ApiException(
                        HttpStatus.NOT_FOUND,
                        "SYNC_ENTITY_NOT_FOUND",
                        "Unsupported sync entity: " + op.entity()
                );
            }

            Instant clampedTs = lwwResolver.clampAndValidate(op.clientUpdatedAt(), serverNow);
            EntityRecordKey key = new EntityRecordKey(op.entity(), op.id());
            PendingOp candidate = new PendingOp(handler, op, clampedTs);

            deduplicated.merge(key, candidate, (existing, incoming) ->
                    lwwResolver.compareTuple(
                            incoming.clampedTs(), request.deviceId(),
                            existing.clampedTs(), request.deviceId()) >= 0
                            ? incoming
                            : existing
            );
        }

        List<SyncOperationResult> results = new ArrayList<>(deduplicated.size());
        for (PendingOp pending : deduplicated.values()) {
            SyncResultStatus status = pending.handler().apply(
                    userId, request.deviceId(), pending.op(), pending.clampedTs(), serverNow);
            results.add(new SyncOperationResult(pending.op().entity(), pending.op().id(), status));
        }

        return new SyncUploadResponse(results);
    }

    private record EntityRecordKey(String entity, UUID id) {}

    private record PendingOp(SyncEntityHandler handler, SyncOperation op, Instant clampedTs) {}
}
