package com.sawt.common.audit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class AuditServiceTest {

    @Autowired
    private AuditService auditService;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void setUp() {
        auditLogRepository.deleteAll();
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void redactsSensitiveMetadataKeys() {
        auditService.log(AuditEventType.LOGIN_FAILED, null, Map.of(
                "reason", "BAD_PASSWORD",
                "password", "plain-secret",
                "refreshToken", "rt-123",
                "apiSecret", "sec-456",
                "nested", Map.of(
                        "authorization", "Bearer abc",
                        "apiKey", "key-789",
                        "safe", "ok"
                ),
                "items", List.of(
                        Map.of("otp", "123456", "cookie", "sid=xyz", "credential", "cred", "passwordHash", "h1")
                )
        ));

        List<AuditService.AuditEntryView> entries = auditService.findByEventType(AuditEventType.LOGIN_FAILED);
        assertThat(entries).hasSize(1);
        Map<String, Object> meta = entries.getFirst().metadata();
        assertThat(meta)
                .containsEntry("reason", "BAD_PASSWORD")
                .containsEntry("password", "[REDACTED]")
                .containsEntry("refreshToken", "[REDACTED]")
                .containsEntry("apiSecret", "[REDACTED]");
        assertThat(meta.get("nested")).isEqualTo(Map.of(
                "authorization", "[REDACTED]",
                "apiKey", "[REDACTED]",
                "safe", "ok"
        ));
        assertThat(meta.get("items")).isEqualTo(List.of(Map.of(
                "otp", "[REDACTED]",
                "cookie", "[REDACTED]",
                "credential", "[REDACTED]",
                "passwordHash", "[REDACTED]"
        )));
        assertThat(meta.toString()).doesNotContain("plain-secret", "rt-123", "sec-456", "Bearer abc", "key-789", "123456", "sid=xyz");
    }

    @Test
    void rejectsNoneSentinelEventType() {
        assertThatThrownBy(() -> auditService.log(AuditEventType.NONE, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fallsBackWithoutThrowingWhenMetadataCannotBeSerialized() {
        Object unserializable = new Object() {
            @SuppressWarnings("unused")
            public Object getSelf() {
                return this;
            }
        };

        auditService.log(AuditEventType.SIGNUP, null, Map.of("bad", unserializable));

        List<AuditService.AuditEntryView> entries = auditService.findByEventType(AuditEventType.SIGNUP);
        assertThat(entries).hasSize(1);
        assertThat(entries.getFirst().metadata())
                .isEqualTo(Map.of("_error", "metadata_unserializable"));
    }

    @Test
    void ignoresXForwardedForWhenUntrusted() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.5");
        request.addHeader("X-Forwarded-For", "203.0.113.99");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        auditService.log(AuditEventType.SIGNUP, null);

        List<AuditService.AuditEntryView> entries = auditService.findByEventType(AuditEventType.SIGNUP);
        assertThat(entries).hasSize(1);
        assertThat(entries.getFirst().ipAddress()).isEqualTo("10.0.0.5");
    }

    @Test
    void logIndependentSurvivesCallerRollback() {
        transactionTemplate.executeWithoutResult(status -> {
            auditService.logIndependent(AuditEventType.LOGIN_FAILED, null, Map.of("reason", "BAD_PASSWORD"));
            status.setRollbackOnly();
        });

        assertThat(auditService.findByEventType(AuditEventType.LOGIN_FAILED)).hasSize(1);
    }
}
