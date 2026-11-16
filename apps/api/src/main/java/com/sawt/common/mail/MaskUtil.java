package com.sawt.common.mail;

/**
 * Utility for masking sensitive user data such as email addresses in logs to prevent
 * accidental Personally Identifiable Information (PII) leakage while preserving
 * sufficient context for operational troubleshooting.
 */
final class MaskUtil {

    private MaskUtil() {
    }

    /**
     * Masks an email address by preserving only the first character of the local part and the full domain.
     * For example, {@code omar@example.com} becomes {@code o***@example.com}.
     * If the address is null, empty, or lacks an adequate local part, a redacted mask is returned.
     *
     * @param email raw email address
     * @return masked email representation safe for logging
     */
    static String email(String email) {
        if (email == null || email.isBlank()) {
            return "***";
        }
        int at = email.indexOf('@');
        if (at <= 1) {
            return "***" + (at >= 0 ? email.substring(at) : "");
        }
        return email.charAt(0) + "***" + email.substring(at);
    }
}
