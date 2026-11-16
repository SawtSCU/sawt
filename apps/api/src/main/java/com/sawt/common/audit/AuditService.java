package com.sawt.common.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Centralized security audit logger backed by the {@code audit_log} table.
 * Automatically captures client IP and {@code User-Agent} via {@link RequestContextProvider},
 * redacts sensitive metadata keys, and never throws on metadata serialization failure.
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);
    private static final Pattern SENSITIVE_KEY = Pattern.compile("(?i).*(password|token|secret).*");
    private static final String UNSERIALIZABLE_FALLBACK = "{\"_error\":\"metadata_unserializable\"}";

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
    private final RequestContextProvider requestContextProvider;

    AuditService(
            AuditLogRepository auditLogRepository,
            ObjectMapper objectMapper,
            RequestContextProvider requestContextProvider
    ) {
        this.auditLogRepository = auditLogRepository;
        this.objectMapper = objectMapper;
        this.requestContextProvider = requestContextProvider;
    }

    /**
     * Persists a security audit event in the caller's transaction (fail-closed).
     */
    @Transactional
    public void log(AuditEventType eventType, UUID userId, Map<String, Object> metadata) {
        persist(eventType, userId, metadata);
    }

    /**
     * Persists a security audit event without additional metadata in the caller's transaction.
     */
    @Transactional
    public void log(AuditEventType eventType, UUID userId) {
        persist(eventType, userId, Map.of());
    }

    /**
     * Persists a security audit event in an independent transaction so it survives caller rollbacks
     * (e.g. failed login attempts or rate-limit rejections).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void logIndependent(AuditEventType eventType, UUID userId, Map<String, Object> metadata) {
        persist(eventType, userId, metadata);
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

    private void persist(AuditEventType eventType, UUID userId, Map<String, Object> metadata) {
        RequestContextProvider.RequestMetadata ctx = requestContextProvider.current();
        String metadataJson = serializeMetadata(redact(metadata));

        auditLogRepository.save(new AuditLog(
                userId,
                eventType.name(),
                ctx.ipAddress(),
                ctx.userAgent(),
                metadataJson
        ));
    }

    private static Map<String, Object> redact(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : metadata.entrySet()) {
            String key = entry.getKey();
            if (key != null && SENSITIVE_KEY.matcher(key).matches()) {
                sanitized.put(key, "[REDACTED]");
            } else {
                sanitized.put(key, entry.getValue());
            }
        }
        return sanitized;
    }

    private String serializeMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (RuntimeException ex) {
            log.warn("Failed to serialize audit metadata, using fallback: {}", ex.getMessage());
            return UNSERIALIZABLE_FALLBACK;
        }
    }

    private static AuditEntryView toView(AuditLog logEntry) {
        return new AuditEntryView(
                logEntry.getId(),
                logEntry.getUserId(),
                logEntry.getEventType(),
                logEntry.getIpAddress(),
                logEntry.getUserAgent(),
                logEntry.getMetadata(),
                logEntry.getCreatedAt()
        );
    }
}
