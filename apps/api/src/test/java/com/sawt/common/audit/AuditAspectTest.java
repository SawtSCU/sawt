package com.sawt.common.audit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class AuditAspectTest {

    @Autowired
    private SampleAuditedService sampleService;

    @Autowired
    private AuditService auditService;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        auditLogRepository.deleteAll();
        jdbcTemplate.update("DELETE FROM users WHERE email LIKE 'audit-test-%@example.com'");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private UUID createTestUser() {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, email_verified) VALUES (?, ?, false)",
                userId,
                "audit-test-" + userId + "@example.com");
        return userId;
    }

    @Test
    void logsDeclarativelyUsingSpelUserIdAndMetadata() {
        UUID userId = createTestUser();
        sampleService.declarativeLogout(userId, true);

        List<AuditService.AuditEntryView> entries = auditService.findByEventType(AuditEventType.LOGOUT);
        assertThat(entries).hasSize(1);
        assertThat(entries.getFirst().userId()).isEqualTo(userId);
        assertThat(entries.getFirst().metadata()).containsEntry("allDevices", true);
    }

    @Test
    void fallsBackToAuthenticatedJwtSubjectWhenNoUserIdSpecified() {
        UUID jwtUserId = createTestUser();
        Jwt jwt = Jwt.withTokenValue("test-token")
                .header("alg", "RS256")
                .subject(jwtUserId.toString())
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));

        sampleService.authenticatedAction();

        List<AuditService.AuditEntryView> entries = auditService.findByEventType(AuditEventType.EMAIL_VERIFIED);
        assertThat(entries).hasSize(1);
        assertThat(entries.getFirst().userId()).isEqualTo(jwtUserId);
    }

    @Test
    void conditionalAuditingSkipsUnlessMarkRecordedCalled() {
        UUID userId = createTestUser();

        sampleService.conditionalAction(userId, false);
        assertThat(auditService.findByEventType(AuditEventType.PASSWORD_RESET_REQUESTED)).isEmpty();

        sampleService.conditionalAction(userId, true);
        List<AuditService.AuditEntryView> entries = auditService
                .findByEventType(AuditEventType.PASSWORD_RESET_REQUESTED);
        assertThat(entries).hasSize(1);
        assertThat(entries.getFirst().userId()).isEqualTo(userId);
    }

    @Test
    void rollsBackBusinessWriteWhenAuditFailsInsideTransaction() {
        UUID userId = UUID.randomUUID();
        String email = "failclosed-" + userId + "@example.com";

        assertThatThrownBy(() -> sampleService.failClosedAction(userId, email))
                .isInstanceOf(IllegalArgumentException.class);

        Integer userCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM users WHERE id = ?",
                Integer.class,
                userId);
        assertThat(userCount).isZero();
    }

    @Test
    void failureAuditSurvivesBusinessRollbackViaRequiresNew() {
        UUID userId = UUID.randomUUID();
        String email = "failsurvive-" + userId + "@example.com";

        assertThatThrownBy(() -> sampleService.failingAction(userId, email))
                .isInstanceOf(IllegalStateException.class);

        Integer userCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM users WHERE id = ?",
                Integer.class,
                userId);
        assertThat(userCount).isZero();

        List<AuditService.AuditEntryView> failed = auditService.findByEventType(AuditEventType.LOGIN_FAILED);
        assertThat(failed).hasSize(1);
        assertThat(failed.getFirst().metadata()).containsEntry("reason", "TEST_BOOM");
    }

    @Test
    void nestedAuditedScopesRemainIsolated() {
        UUID outerId = createTestUser();
        UUID innerId = createTestUser();

        sampleService.outerAction(outerId, innerId);

        List<AuditService.AuditEntryView> outerEntries = auditService.findByEventType(AuditEventType.SIGNUP);
        List<AuditService.AuditEntryView> innerEntries = auditService.findByEventType(AuditEventType.EMAIL_VERIFIED);

        assertThat(outerEntries).hasSize(1);
        assertThat(outerEntries.getFirst().userId()).isEqualTo(outerId);
        assertThat(outerEntries.getFirst().metadata()).isEqualTo(Map.of("scope", "outer"));

        assertThat(innerEntries).hasSize(1);
        assertThat(innerEntries.getFirst().userId()).isEqualTo(innerId);
        assertThat(innerEntries.getFirst().metadata()).isEqualTo(Map.of("scope", "inner"));
    }

    @TestConfiguration
    static class Config {
        @Bean
        SampleInnerService sampleInnerService() {
            return new SampleInnerService();
        }

        @Bean
        SampleAuditedService sampleAuditedService(JdbcTemplate jdbcTemplate, SampleInnerService innerService) {
            return new SampleAuditedService(jdbcTemplate, innerService);
        }
    }

    public static class SampleInnerService {
        @Transactional
        @Audited(AuditEventType.EMAIL_VERIFIED)
        public void innerAction(UUID innerId) {
            AuditContext.userId(innerId);
            AuditContext.meta("scope", "inner");
        }
    }

    public static class SampleAuditedService {

        private final JdbcTemplate jdbcTemplate;
        private final SampleInnerService innerService;

        SampleAuditedService(JdbcTemplate jdbcTemplate, SampleInnerService innerService) {
            this.jdbcTemplate = jdbcTemplate;
            this.innerService = innerService;
        }

        @Transactional
        @Audited(value = AuditEventType.LOGOUT, userId = "#uid", metadata = "allDevices=#all")
        public void declarativeLogout(UUID uid, boolean all) {
        }

        @Transactional
        @Audited(AuditEventType.EMAIL_VERIFIED)
        public void authenticatedAction() {
        }

        @Transactional
        @Audited(value = AuditEventType.PASSWORD_RESET_REQUESTED, conditional = true)
        public void conditionalAction(UUID uid, boolean shouldRecord) {
            if (shouldRecord) {
                AuditContext.userId(uid);
                AuditContext.markRecorded();
            }
        }

        @Transactional
        @Audited(AuditEventType.NONE)
        public void failClosedAction(UUID userId, String email) {
            jdbcTemplate.update(
                    "INSERT INTO users (id, email, email_verified) VALUES (?, ?, false)",
                    userId,
                    email);
        }

        @Transactional
        @Audited(value = AuditEventType.LOGIN_SUCCESS, onFailure = AuditEventType.LOGIN_FAILED)
        public void failingAction(UUID userId, String email) {
            jdbcTemplate.update(
                    "INSERT INTO users (id, email, email_verified) VALUES (?, ?, false)",
                    userId,
                    email);
            AuditContext.meta("reason", "TEST_BOOM");
            throw new IllegalStateException("boom");
        }

        @Transactional
        @Audited(AuditEventType.SIGNUP)
        public void outerAction(UUID outerId, UUID innerId) {
            AuditContext.userId(outerId);
            AuditContext.meta("scope", "outer");
            innerService.innerAction(innerId);
        }
    }
}
