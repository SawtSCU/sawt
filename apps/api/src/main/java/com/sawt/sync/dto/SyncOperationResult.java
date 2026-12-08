package com.sawt.sync.dto;

import java.util.UUID;

public record SyncOperationResult(
        String entity,
        UUID id,
        SyncResultStatus status
) {}
