package com.sawt.sync;

import com.sawt.common.security.JwtUtils;
import com.sawt.sync.dto.SyncUploadRequest;
import com.sawt.sync.dto.SyncUploadResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST upload connector for PowerSync offline client mutations.
 */
@RestController
@RequestMapping("/api/v1/sync")
@RequiredArgsConstructor
public class SyncController {

    private final SyncUploadService syncUploadService;

    @PostMapping("/upload")
    public SyncUploadResponse upload(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody SyncUploadRequest request
    ) {
        return syncUploadService.upload(JwtUtils.userId(jwt), request);
    }
}
