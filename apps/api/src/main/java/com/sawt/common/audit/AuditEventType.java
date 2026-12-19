package com.sawt.common.audit;

public enum AuditEventType {
    SIGNUP,
    EMAIL_VERIFIED,
    LOGIN_SUCCESS,
    LOGIN_FAILED,
    TOKEN_ROTATED,
    TOKEN_REUSE_DETECTED,
    LOGOUT,
    PASSWORD_RESET_REQUESTED,
    PASSWORD_RESET_COMPLETED,
    ACCOUNT_ERASE_REQUESTED,
    ACCOUNT_ERASE_CANCELLED,
    ACCOUNT_ERASED,
    RATE_LIMIT_EXCEEDED,
    /** Sentinel default for optional annotation attributes; never persisted. */
    NONE
}
