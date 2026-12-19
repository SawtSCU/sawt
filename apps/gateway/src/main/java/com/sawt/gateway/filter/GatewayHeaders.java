package com.sawt.gateway.filter;

/**
 * Shared HTTP header names and exchange attribute keys used by gateway filters.
 */
public final class GatewayHeaders {

    public static final String REQUEST_ID = "X-Request-Id";
    public static final String USER_ID = "X-User-Id";
    public static final String GATEWAY_AUTH = "X-Gateway-Auth";
    public static final String FORWARDED_FOR = "X-Forwarded-For";
    public static final String REQUEST_ID_ATTR = "sawt.requestId";

    private GatewayHeaders() {
    }
}
