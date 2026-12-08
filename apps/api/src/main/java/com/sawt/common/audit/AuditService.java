package com.sawt.common.audit;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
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
@Slf4j
@Service
public class AuditService {

    private static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(?i).*(password|token|secret|authorization|cookie|credential|otp|api[_-]?key|hash|phone|contact[_-]?name).*"
    );
    private static final Map<String, Object> UNSERIALIZABLE_FALLBACK = Map.of("_error", "metadata_unserializable");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public record AuditEntryView(
            Long id,
            UUID userId,
            String eventType,
            String ipAddress,
            String userAgent,
            Map<String, Object> metadata,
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
        if (eventType == null || eventType == AuditEventType.NONE) {
            throw new IllegalArgumentException("AuditEventType must be a concrete event type.");
        }
        RequestContextProvider.RequestMetadata ctx = requestContextProvider.current();
        Map<String, Object> normalized = normalizeMetadata(metadata);
        Map<String, Object> sanitizedMetadata = normalized == null ? null : redactMap(normalized);

        auditLogRepository.save(new AuditLog(
                userId,
                eventType.name(),
                ctx.ipAddress(),
                ctx.userAgent(),
                sanitizedMetadata
        ));
    }

    private static Map<String, Object> redactMap(Map<?, ?> metadata) {
        Map<String, Object> sanitized = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : metadata.entrySet()) {
            String key = entry.getKey() == null ? null : String.valueOf(entry.getKey());
            if (key != null && SENSITIVE_KEY.matcher(key).matches()) {
                sanitized.put(key, "[REDACTED]");
            } else {
                sanitized.put(key, redactValue(entry.getValue()));
            }
        }
        return sanitized;
    }

    private static Object redactValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            return redactMap(map);
        }
        if (value instanceof List<?> list) {
            return list.stream().map(AuditService::redactValue).toList();
        }
        return value;
    }

    private Map<String, Object> normalizeMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        try {
            // Round-trip via ObjectMapper so unserializable values trigger the fallback before persistence
            String json = objectMapper.writeValueAsString(metadata);
            return objectMapper.readValue(json, MAP_TYPE);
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
