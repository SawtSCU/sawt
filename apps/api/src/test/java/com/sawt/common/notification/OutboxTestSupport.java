package com.sawt.common.notification;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Component
public class OutboxTestSupport {

    private final OutboxRepository outboxRepository;
    private final OutboxRelay outboxRelay;

    OutboxTestSupport(OutboxRepository outboxRepository, OutboxRelay outboxRelay) {
        this.outboxRepository = outboxRepository;
        this.outboxRelay = outboxRelay;
    }

    public void drainOnce() {
        outboxRelay.drainOnce();
    }

    public List<OutboxEntry> findAll() {
        return outboxRepository.findAll();
    }

    @Transactional
    public void clearAll() {
        outboxRepository.deleteAll();
    }
}
