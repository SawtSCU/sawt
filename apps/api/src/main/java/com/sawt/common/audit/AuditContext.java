package com.sawt.common.audit;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Thread-local, stack-scoped enrichment holder managed by {@link AuditAspect}.
 * Allows {@link Audited} methods to attach locally resolved {@code userId} or metadata,
 * confirm conditional anti-enumeration events, or suppress auditing on specific branches
 * without coupling business logic to {@link AuditService}.
 */
public final class AuditContext {

    private static final ThreadLocal<Deque<Scope>> SCOPES = ThreadLocal.withInitial(ArrayDeque::new);

    private AuditContext() {
    }

    /** Sets the target user ID for the active {@link Audited} invocation. */
    public static void userId(UUID userId) {
        Scope scope = current();
        if (scope != null) {
            scope.userId = userId;
        }
    }

    /** Attaches a metadata entry to the active {@link Audited} invocation. */
    public static void meta(String key, Object value) {
        Scope scope = current();
        if (scope != null && key != null) {
            scope.metadata.put(key, value);
        }
    }

    /** Signals that a {@code conditional = true} audited action actually occurred. */
    public static void markRecorded() {
        Scope scope = current();
        if (scope != null) {
            scope.recorded = true;
        }
    }

    /** Suppresses auditing for the active {@link Audited} invocation (both success and failure). */
    public static void skip() {
        Scope scope = current();
        if (scope != null) {
            scope.skipped = true;
        }
    }

    static Scope push() {
        Scope scope = new Scope();
        SCOPES.get().push(scope);
        return scope;
    }

    static void pop() {
        Deque<Scope> stack = SCOPES.get();
        if (!stack.isEmpty()) {
            stack.pop();
        }
        if (stack.isEmpty()) {
            SCOPES.remove();
        }
    }

    static Scope current() {
        return SCOPES.get().peek();
    }

    static final class Scope {
        UUID userId;
        final Map<String, Object> metadata = new LinkedHashMap<>();
        boolean recorded;
        boolean skipped;
    }
}
