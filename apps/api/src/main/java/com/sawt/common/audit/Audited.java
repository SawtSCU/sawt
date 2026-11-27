package com.sawt.common.audit;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declaratively records a security audit event around a Spring-managed bean method via {@link AuditAspect}.
 * Runs inside {@code @Transactional} boundaries so success events remain fail-closed while failure events
 * default to {@code REQUIRES_NEW} and survive caller rollbacks.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Audited {

    /** Event persisted when the annotated method returns normally. */
    AuditEventType value();

    /** Optional event persisted when the annotated method throws an exception. */
    AuditEventType onFailure() default AuditEventType.NONE;

    /**
     * Optional SpEL expression resolving a {@link java.util.UUID} user ID
     * (method parameters are bound by name, plus {@code #result} on success and {@code #ex} on failure).
     */
    String userId() default "";

    /**
     * Optional {@code key=SpEL} metadata entries evaluated on normal return
     * (e.g. {@code "allDevices=#request.isAllDevices()"}).
     */
    String[] metadata() default {};

    /**
     * When {@code true}, success auditing is skipped unless the method calls
     * {@link AuditContext#markRecorded()} (useful for anti-enumeration no-op paths).
     */
    boolean conditional() default false;

    /** When {@code true}, success events run in {@code REQUIRES_NEW} instead of the caller's transaction. */
    boolean independent() default false;

    /** When {@code true} (default), {@link #onFailure()} events run in {@code REQUIRES_NEW}. */
    boolean independentOnFailure() default true;
}
