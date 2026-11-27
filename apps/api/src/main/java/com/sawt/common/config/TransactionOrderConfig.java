package com.sawt.common.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * Places Spring's {@code @Transactional} advisor outside lowest-precedence aspects such as
 * {@code AuditAspect} so fail-closed audit writes execute inside the caller's transaction.
 */
@Configuration
@EnableTransactionManagement(order = Ordered.LOWEST_PRECEDENCE - 10)
public class TransactionOrderConfig {
}
