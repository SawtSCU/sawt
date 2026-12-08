package com.sawt.sync.dto;

import java.util.List;

public record SyncUploadResponse(
        List<SyncOperationResult> results
) {}
