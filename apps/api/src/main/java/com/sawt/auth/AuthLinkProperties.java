package com.sawt.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Configuration properties for HTTPS Android App Links sent in authentication emails
 * under the {@code sawt.auth.links} prefix.
 *
 * @param baseUrl base origin used to construct action links; defaults to {@code https://sawt.app}
 */
@ConfigurationProperties(prefix = "sawt.auth.links")
public record AuthLinkProperties(String baseUrl) {

    public static final String DEFAULT_BASE_URL = "https://sawt.app";
    public static final String VERIFY_EMAIL_PATH = "/auth/verify-email";
    public static final String RESET_PASSWORD_PATH = "/auth/reset-password";

    public AuthLinkProperties {
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = DEFAULT_BASE_URL;
        }
        baseUrl = baseUrl.trim().replaceAll("/+$", "");

        URI parsed;
        try {
            parsed = URI.create(baseUrl);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                    "sawt.auth.links.base-url must include a valid host, got: " + baseUrl,
                    ex
            );
        }
        String scheme = parsed.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException(
                    "sawt.auth.links.base-url must use http or https scheme, got: " + baseUrl
            );
        }
        if (parsed.getHost() == null || parsed.getHost().isBlank()) {
            throw new IllegalArgumentException(
                    "sawt.auth.links.base-url must include a valid host, got: " + baseUrl
            );
        }
    }

    /**
     * Builds an action URL by appending {@code path} and a URL-encoded {@code token} query parameter
     * to the configured {@link #baseUrl()}.
     *
     * @param path     relative route path (for example {@code /auth/verify-email})
     * @param rawToken raw one-time token to encode in the {@code token} query parameter
     * @return absolute HTTP(S) action URL string
     */
    public String buildActionUrl(String path, String rawToken) {
        String base = UriComponentsBuilder.fromUriString(baseUrl)
                .path(path)
                .encode()
                .toUriString();
        String encodedToken = URLEncoder.encode(rawToken, StandardCharsets.UTF_8);
        return base + "?token=" + encodedToken;
    }
}
