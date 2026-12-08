package com.sawt.common.audit;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.Ordered;
import org.springframework.core.StandardReflectionParameterNameDiscoverer;
import org.springframework.core.annotation.Order;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Intercepts {@link Audited} methods inside {@code @Transactional} boundaries,
 * manages {@link AuditContext} lifecycle, resolves user ID and metadata, and delegates persistence
 * to {@link AuditService}.
 */
@Slf4j
@Aspect
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class AuditAspect {

    private final AuditService auditService;
    private final ExpressionParser parser = new SpelExpressionParser();
    private final StandardReflectionParameterNameDiscoverer paramDiscoverer =
            new StandardReflectionParameterNameDiscoverer();

    @Around("@annotation(audited)")
    Object aroundAudited(ProceedingJoinPoint joinPoint, Audited audited) throws Throwable {
        AuditContext.Scope scope = AuditContext.push();
        try {
            Object result = joinPoint.proceed();
            handleSuccess(joinPoint, audited, scope, result);
            return result;
        } catch (Throwable ex) {
            handleFailure(joinPoint, audited, scope, ex);
            throw ex;
        } finally {
            AuditContext.pop();
        }
    }

    private void handleSuccess(
            ProceedingJoinPoint joinPoint,
            Audited audited,
            AuditContext.Scope scope,
            Object result
    ) {
        if (scope.skipped || (audited.conditional() && !scope.recorded)) {
            return;
        }
        EvaluationContext evalCtx = buildEvaluationContext(joinPoint, result, null);
        UUID userId = resolveUserId(audited, scope, evalCtx);
        Map<String, Object> metadata = resolveSuccessMetadata(audited, scope, evalCtx);
        auditService.log(audited.value(), userId, metadata);
    }

    private void handleFailure(
            ProceedingJoinPoint joinPoint,
            Audited audited,
            AuditContext.Scope scope,
            Throwable ex
    ) {
        if (scope.skipped || audited.onFailure() == AuditEventType.NONE) {
            return;
        }
        EvaluationContext evalCtx = buildEvaluationContext(joinPoint, null, ex);
        UUID userId = resolveUserId(audited, scope, evalCtx);
        Map<String, Object> metadata = new LinkedHashMap<>(scope.metadata);
        persist(audited.onFailure(), userId, metadata, audited.independentOnFailure());
    }

    private void persist(AuditEventType eventType, UUID userId, Map<String, Object> metadata, boolean independent) {
        if (independent) {
            auditService.logIndependent(eventType, userId, metadata);
        } else {
            auditService.log(eventType, userId, metadata);
        }
    }

    private EvaluationContext buildEvaluationContext(ProceedingJoinPoint joinPoint, Object result, Throwable ex) {
        StandardEvaluationContext ctx = new StandardEvaluationContext();
        Method method = ((MethodSignature) joinPoint.getSignature()).getMethod();
        String[] paramNames = paramDiscoverer.getParameterNames(method);
        Object[] args = joinPoint.getArgs();
        if (paramNames != null) {
            for (int i = 0; i < paramNames.length && i < args.length; i++) {
                ctx.setVariable(paramNames[i], args[i]);
            }
        }
        ctx.setVariable("result", result);
        ctx.setVariable("ex", ex);
        return ctx;
    }

    private UUID resolveUserId(Audited audited, AuditContext.Scope scope, EvaluationContext evalCtx) {
        if (scope.userId != null) {
            return scope.userId;
        }
        if (!audited.userId().isBlank()) {
            Object evaluated = evaluateSafe(audited.userId(), evalCtx);
            if (evaluated instanceof UUID uuid) {
                return uuid;
            }
            if (evaluated instanceof String str && !str.isBlank()) {
                return parseUuidOrNull(str);
            }
        }
        return extractAuthenticatedUserId();
    }

    private Map<String, Object> resolveSuccessMetadata(
            Audited audited,
            AuditContext.Scope scope,
            EvaluationContext evalCtx
    ) {
        Map<String, Object> merged = new LinkedHashMap<>();
        for (String entry : audited.metadata()) {
            int sep = entry.indexOf('=');
            if (sep <= 0 || sep == entry.length() - 1) {
                continue;
            }
            String key = entry.substring(0, sep).trim();
            String expr = entry.substring(sep + 1).trim();
            merged.put(key, evaluateSafe(expr, evalCtx));
        }
        merged.putAll(scope.metadata);
        return merged;
    }

    private Object evaluateSafe(String expression, EvaluationContext evalCtx) {
        try {
            return parser.parseExpression(expression).getValue(evalCtx);
        } catch (RuntimeException ex) {
            log.warn("Failed to evaluate @Audited SpEL expression '{}': {}", expression, ex.getMessage());
            return null;
        }
    }

    private static UUID extractAuthenticatedUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Jwt jwt && jwt.getSubject() != null) {
            return parseUuidOrNull(jwt.getSubject());
        }
        return null;
    }

    private static UUID parseUuidOrNull(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
