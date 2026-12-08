package com.sawt.sync;

import com.sawt.common.exception.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LwwResolverTest {

    private final LwwResolver resolver = new LwwResolver();

    @Test
    @DisplayName("Should clamp future timestamps beyond +5 minutes and reject timestamps older than 1 year")
    void shouldClampFutureAndRejectAncient() {
        Instant now = Instant.parse("2026-11-27T12:00:00Z");

        Instant withinWindow = now.plus(2, ChronoUnit.MINUTES);
        assertThat(resolver.clampAndValidate(withinWindow, now)).isEqualTo(withinWindow);

        Instant farFuture = now.plus(60, ChronoUnit.MINUTES);
        assertThat(resolver.clampAndValidate(farFuture, now)).isEqualTo(now.plus(5, ChronoUnit.MINUTES));

        Instant tooOld = now.minus(366, ChronoUnit.DAYS);
        assertThatThrownBy(() -> resolver.clampAndValidate(tooOld, now))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getStatus())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("Should resolve LWW deterministically by (clientUpdatedAt, deviceId)")
    void shouldCompareByTimestampThenDeviceId() {
        Instant t1 = Instant.parse("2026-11-27T10:00:00Z");
        Instant t2 = Instant.parse("2026-11-27T10:01:00Z");
        UUID lowDev = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID highDev = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");

        assertThat(resolver.compare(t2, lowDev, t1, highDev)).isEqualTo(LwwResolver.Decision.INCOMING_WINS);
        assertThat(resolver.compare(t1, highDev, t2, lowDev)).isEqualTo(LwwResolver.Decision.STALE);
        assertThat(resolver.compare(t1, highDev, t1, lowDev)).isEqualTo(LwwResolver.Decision.INCOMING_WINS);
        assertThat(resolver.compare(t1, lowDev, t1, highDev)).isEqualTo(LwwResolver.Decision.STALE);
        assertThat(resolver.compare(t1, lowDev, t1, lowDev)).isEqualTo(LwwResolver.Decision.IDEMPOTENT_REPLAY);
    }
}
