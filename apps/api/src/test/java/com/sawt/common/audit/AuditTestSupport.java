package com.sawt.common.audit;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class AuditTestSupport {

    private final AuditLogRepository auditLogRepository;

    AuditTestSupport(AuditLogRepository auditLogRepository) {
        this.auditLogRepository = auditLogRepository;
    }

    @Transactional
    public void clearAll() {
        auditLogRepository.deleteAll();
    }
}
