package com.sawt.common.audit;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Centralized security audit logger backed by the {@code audit_log} table.
 * Automatically captures client IP and {@code User-Agent} from the active HTTP request;
 * callers must never include plaintext passwords or raw tokens in metadata.
 */
@Service
public class AuditService {

    public record AuditEntryView(
            Long id,
            UUID userId,
            String eventType,
            String ipAddress,
            String userAgent,
            String metadata,
            Instant createdAt
    ) {}

    private final AuditLogRepository auditLogRepository;
    private final ObjectMapper objectMapper;

    public AuditService(AuditLogRepository auditLogRepository, ObjectMapper objectMapper) {
        this.auditLogRepository = auditLogRepository;
        this.objectMapper = objectMapper;
    }

    /**
     * Persists a security audit event with optional JSON metadata in the current transaction.
     */
    @Transactional
    public void log(AuditEventType eventType, UUID userId, Map<String, Object> metadata) {
        HttpServletRequest request = currentRequest();
        String ipAddress = extractClientIp(request);
        String userAgent = extractUserAgent(request);
        String metadataJson = (metadata == null || metadata.isEmpty())
                ? null
                : objectMapper.writeValueAsString(metadata);

        auditLogRepository.save(new AuditLog(
                userId,
                eventType.name(),
                ipAddress,
                userAgent,
                metadataJson
        ));
    }

    /**
     * Persists a security audit event without additional metadata.
     */
    @Transactional
    public void log(AuditEventType eventType, UUID userId) {
        log(eventType, userId, Map.of());
    }

    @Transactional(readOnly = true)
    public List<AuditEntryView> findByUserId(UUID userId) {
        return auditLogRepository.findByUserIdOrderByCreatedAtDesc(userId)
                .stream()
                .map(AuditService::toView)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<AuditEntryView> findByEventType(AuditEventType eventType) {
        return auditLogRepository.findByEventTypeOrderByCreatedAtDesc(eventType.name())
                .stream()
                .map(AuditService::toView)
                .toList();
    }

    @Transactional
    public void clearAll() {
        auditLogRepository.deleteAll();
    }

    private static AuditEntryView toView(AuditLog log) {
        return new AuditEntryView(
                log.getId(),
                log.getUserId(),
                log.getEventType(),
                log.getIpAddress(),
                log.getUserAgent(),
                log.getMetadata(),
                log.getCreatedAt()
        );
    }

    private static HttpServletRequest currentRequest() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            return attrs.getRequest();
        }
        return null;
    }

    private static String extractClientIp(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    private static String extractUserAgent(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String ua = request.getHeader("User-Agent");
        if (ua != null && ua.length() > 512) {
            return ua.substring(0, 512);
        }
        return ua;
    }
}
