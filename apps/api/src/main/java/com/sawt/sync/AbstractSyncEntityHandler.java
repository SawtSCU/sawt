package com.sawt.sync;

import com.sawt.common.exception.ApiException;
import com.sawt.sync.dto.SyncOperation;
import com.sawt.sync.dto.SyncOperationType;
import com.sawt.sync.dto.SyncResultStatus;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Shared Whole-Row LWW, tenancy, singleton, live-cap, and tombstone execution template
 * for all PowerSync-replicated entities.
 */
public abstract class AbstractSyncEntityHandler<E extends SyncedEntity> implements SyncEntityHandler {

    private final SyncedEntityRepository<E> repository;
    private final LwwResolver lwwResolver;

    protected AbstractSyncEntityHandler(SyncedEntityRepository<E> repository, LwwResolver lwwResolver) {
        this.repository = repository;
        this.lwwResolver = lwwResolver;
    }

    @Override
    public SyncResultStatus apply(UUID userId, UUID deviceId, SyncOperation op, Instant clampedTs, Instant serverNow) {
        if (isSingleton() && !op.id().equals(userId)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED",
                    entityName() + " is a singleton; id must equal authenticated userId."
            );
        }

        Optional<E> existingOpt = repository.findById(op.id());
        if (existingOpt.isEmpty()) {
            if (op.op() == SyncOperationType.DELETE) {
                E tombstone = newEmpty();
                tombstone.initNew(op.id(), userId, clampedTs, deviceId, serverNow);
                applyTombstoneDefaults(tombstone);
                tombstone.markTombstone(clampedTs, deviceId, serverNow);
                repository.save(tombstone);
                return SyncResultStatus.APPLIED;
            }
            JsonNode data = requireData(op);
            enforceLiveCap(userId);
            E created = newEmpty();
            created.initNew(op.id(), userId, clampedTs, deviceId, serverNow);
            applyData(created, data);
            repository.save(created);
            return SyncResultStatus.APPLIED;
        }

        E existing = existingOpt.get();
        if (!existing.getUserId().equals(userId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Record belongs to another user.");
        }

        LwwResolver.Decision decision = lwwResolver.compare(
                clampedTs, deviceId, existing.getClientUpdatedAt(), existing.getLastModifiedDeviceId());

        if (decision == LwwResolver.Decision.IDEMPOTENT_REPLAY) {
            return SyncResultStatus.APPLIED;
        }
        if (decision == LwwResolver.Decision.STALE) {
            return SyncResultStatus.STALE;
        }

        if (op.op() == SyncOperationType.DELETE) {
            existing.markTombstone(clampedTs, deviceId, serverNow);
            repository.save(existing);
            return SyncResultStatus.APPLIED;
        }

        JsonNode data = requireData(op);
        if (existing.isDeleted()) {
            // Resurrection of a tombstoned row counts toward the user's live record cap
            enforceLiveCap(userId);
        }
        applyData(existing, data);
        existing.touchLive(clampedTs, deviceId, serverNow);
        repository.save(existing);
        return SyncResultStatus.APPLIED;
    }

    protected boolean isSingleton() {
        return false;
    }

    protected int liveCap() {
        return Integer.MAX_VALUE;
    }

    protected abstract E newEmpty();

    protected abstract void applyData(E entity, JsonNode data);

    protected void applyTombstoneDefaults(E entity) {
    }

    private void enforceLiveCap(UUID userId) {
        int cap = liveCap();
        if (cap < Integer.MAX_VALUE && repository.countByUserIdAndDeletedAtIsNull(userId) >= cap) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    "SYNC_LIMIT_EXCEEDED",
                    entityName() + " limit of " + cap + " live records exceeded."
            );
        }
    }

    protected static JsonNode requireData(SyncOperation op) {
        if (op.data() == null || !op.data().isObject()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "data object is required for UPSERT.");
        }
        return op.data();
    }

    protected static String requireText(JsonNode data, String field, int minLen, int maxLen) {
        JsonNode node = data.get(field);
        if (node == null || !node.isString()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", field + " must be a string.");
        }
        String value = node.asString();
        if (value.length() < minLen || value.length() > maxLen) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED",
                    field + " length must be between " + minLen + " and " + maxLen + "."
            );
        }
        return value;
    }

    protected static String optionalText(JsonNode data, String field, String defaultValue, int maxLen) {
        JsonNode node = data.get(field);
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        if (!node.isString()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", field + " must be a string.");
        }
        String value = node.asString();
        if (value.length() > maxLen) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED",
                    field + " length must not exceed " + maxLen + "."
            );
        }
        return value;
    }

    protected static int optionalInt(JsonNode data, String field, int defaultValue) {
        JsonNode node = data.get(field);
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        if (!node.isIntegralNumber()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", field + " must be an integer.");
        }
        return node.asInt();
    }

    protected static boolean optionalBoolean(JsonNode data, String field, boolean defaultValue) {
        JsonNode node = data.get(field);
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        if (!node.isBoolean()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", field + " must be a boolean.");
        }
        return node.asBoolean();
    }

    protected static UUID optionalUuid(JsonNode data, String field) {
        JsonNode node = data.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", field + " must be a UUID string.");
        }
        try {
            return UUID.fromString(node.asString());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", field + " is not a valid UUID.");
        }
    }
}
