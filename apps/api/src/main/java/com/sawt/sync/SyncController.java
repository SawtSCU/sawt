package com.sawt.sync;

import com.sawt.sync.dto.SyncUploadRequest;
import com.sawt.sync.dto.SyncUploadResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * REST upload connector for PowerSync offline client mutations.
 */
@RestController
@RequestMapping("/api/v1/sync")
public class SyncController {

    private final SyncUploadService syncUploadService;

    public SyncController(SyncUploadService syncUploadService) {
        this.syncUploadService = syncUploadService;
    }

    @PostMapping("/upload")
    public SyncUploadResponse upload(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody SyncUploadRequest request
    ) {
        UUID userId = UUID.fromString(jwt.getSubject());
        return syncUploadService.upload(userId, request);
    }
}
