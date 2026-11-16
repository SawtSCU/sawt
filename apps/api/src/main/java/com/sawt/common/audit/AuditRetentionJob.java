package com.sawt.common.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

@Component
class AuditRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(AuditRetentionJob.class);
    private static final int BATCH_SIZE = 500;

    private final AuditLogRepository auditLogRepository;
    private final AuditProperties auditProperties;
    private final TransactionTemplate transactionTemplate;

    AuditRetentionJob(
            AuditLogRepository auditLogRepository,
            AuditProperties auditProperties,
            TransactionTemplate transactionTemplate
    ) {
        this.auditLogRepository = auditLogRepository;
        this.auditProperties = auditProperties;
        this.transactionTemplate = transactionTemplate;
    }

    @Scheduled(cron = "0 30 3 * * *")
    void scheduledPurge() {
        Instant cutoff = Instant.now().minus(auditProperties.retentionDays(), ChronoUnit.DAYS);
        int deleted = purgeBefore(cutoff);
        if (deleted > 0) {
            log.info("Audit retention purged {} entries older than {} days",
                    deleted, auditProperties.retentionDays());
        }
    }

    int purgeBefore(Instant cutoff) {
        int totalDeleted = 0;
        while (true) {
            Integer batchDeleted = transactionTemplate.execute(status -> {
                List<Long> ids = auditLogRepository.findIdsBefore(cutoff, Pageable.ofSize(BATCH_SIZE));
                if (ids.isEmpty()) {
                    return 0;
                }
                return auditLogRepository.deleteByIdIn(ids);
            });
            int count = batchDeleted == null ? 0 : batchDeleted;
            totalDeleted += count;
            if (count < BATCH_SIZE) {
                break;
            }
        }
        return totalDeleted;
    }
}
