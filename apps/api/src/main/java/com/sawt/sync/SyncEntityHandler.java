package com.sawt.sync;

import com.sawt.sync.dto.SyncOperation;
import com.sawt.sync.dto.SyncResultStatus;

import java.time.Instant;
import java.util.UUID;

public interface SyncEntityHandler {

    String entityName();

    SyncResultStatus apply(UUID userId, UUID deviceId, SyncOperation op, Instant clampedTs, Instant serverNow);
}
