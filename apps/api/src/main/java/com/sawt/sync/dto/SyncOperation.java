package com.sawt.sync.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

public record SyncOperation(
        @NotBlank(message = "entity is required")
        String entity,
        @NotNull(message = "id is required")
        UUID id,
        @NotNull(message = "op is required")
        SyncOperationType op,
        @NotNull(message = "clientUpdatedAt is required")
        Instant clientUpdatedAt,
        JsonNode data
) {}
