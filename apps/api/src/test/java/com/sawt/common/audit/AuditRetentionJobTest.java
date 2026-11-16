package com.sawt.common.audit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class AuditRetentionJobTest {

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private AuditRetentionJob retentionJob;

    @BeforeEach
    void setUp() {
        auditLogRepository.deleteAll();
    }

    @Test
    void purgesEntriesOlderThanCutoff() {
        auditLogRepository.save(new AuditLog(null, AuditEventType.SIGNUP.name(), "127.0.0.1", "JUnit", null));

        int deletedPast = retentionJob.purgeBefore(Instant.now().minus(1, ChronoUnit.HOURS));
        assertThat(deletedPast).isZero();
        assertThat(auditLogRepository.findByEventTypeOrderByCreatedAtDesc(AuditEventType.SIGNUP.name())).hasSize(1);

        int deletedFuture = retentionJob.purgeBefore(Instant.now().plus(1, ChronoUnit.HOURS));
        assertThat(deletedFuture).isEqualTo(1);
        assertThat(auditLogRepository.findByEventTypeOrderByCreatedAtDesc(AuditEventType.SIGNUP.name())).isEmpty();
    }
}
