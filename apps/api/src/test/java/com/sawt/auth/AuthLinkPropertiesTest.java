package com.sawt.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthLinkPropertiesTest {

    @Test
    void defaultsToSawtAppWhenBaseUrlIsBlankOrNull() {
        assertThat(new AuthLinkProperties(null).baseUrl()).isEqualTo("https://sawt.app");
        assertThat(new AuthLinkProperties("   ").baseUrl()).isEqualTo("https://sawt.app");
    }

    @Test
    void trimsTrailingSlashesAndBuildsEncodedActionUrls() {
        AuthLinkProperties props = new AuthLinkProperties("https://links.sawt.app///");

        assertThat(props.baseUrl()).isEqualTo("https://links.sawt.app");
        assertThat(props.buildActionUrl(AuthLinkProperties.VERIFY_EMAIL_PATH, "abc+def=123"))
                .isEqualTo("https://links.sawt.app/auth/verify-email?token=abc%2Bdef%3D123");
        assertThat(props.buildActionUrl(AuthLinkProperties.RESET_PASSWORD_PATH, "tok 1&2"))
                .isEqualTo("https://links.sawt.app/auth/reset-password?token=tok+1%262");
    }

    @Test
    void acceptsHttpBaseUrlForLocalDevelopment() {
        AuthLinkProperties props = new AuthLinkProperties("http://localhost:8080/");

        assertThat(props.buildActionUrl(AuthLinkProperties.VERIFY_EMAIL_PATH, "dev-tok"))
                .isEqualTo("http://localhost:8080/auth/verify-email?token=dev-tok");
    }

    @Test
    void rejectsNonHttpSchemesAndMissingHost() {
        assertThatThrownBy(() -> new AuthLinkProperties("sawt://auth"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("http or https");

        assertThatThrownBy(() -> new AuthLinkProperties("https://"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("valid host");
    }
}
