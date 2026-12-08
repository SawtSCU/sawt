package com.sawt.sync.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.util.List;
import java.util.UUID;

public record SyncUploadRequest(
        @NotNull(message = "deviceId is required")
        UUID deviceId,
        @NotEmpty(message = "operations must not be empty")
        @Valid
        List<SyncOperation> operations
) {}
