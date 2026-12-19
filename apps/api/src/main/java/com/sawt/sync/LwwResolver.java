package com.sawt.sync;

import com.sawt.common.exception.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * Deterministic whole-row Last-Write-Wins (LWW) comparator and clock-skew
 * guard.
 * <p>
 * Clamps future timestamps beyond {@code serverNow + 5 minutes} to prevent
 * future-timestamp
 * poisoning, and rejects timestamps older than {@code serverNow - 365 days}
 * with HTTP 400.
 */
@Component
public class LwwResolver {

    private static final long MAX_FUTURE_MINUTES = 5;
    private static final long MAX_PAST_DAYS = 365;

    enum Decision {
        INCOMING_WINS,
        IDEMPOTENT_REPLAY,
        STALE
    }

    Instant clampAndValidate(Instant clientUpdatedAt, Instant serverNow) {
        if (clientUpdatedAt.isBefore(serverNow.minus(MAX_PAST_DAYS, ChronoUnit.DAYS))) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED",
                    "clientUpdatedAt cannot be more than 1 year in the past.");
        }
        Instant maxAllowed = serverNow.plus(MAX_FUTURE_MINUTES, ChronoUnit.MINUTES);
        Instant clamped = clientUpdatedAt.isAfter(maxAllowed) ? maxAllowed : clientUpdatedAt; // safe guard from skewed
                                                                                              // clocks
        // PostgreSQL TIMESTAMPTZ has microsecond precision; truncate nanoseconds so
        // exact replays match DB values
        return clamped.truncatedTo(ChronoUnit.MICROS);
    }

    Decision compare(Instant inTs, UUID inDeviceId, Instant dbTs, UUID dbDeviceId) {
        int cmp = compareTuple(inTs, inDeviceId, dbTs, dbDeviceId);
        if (cmp > 0) {
            return Decision.INCOMING_WINS;
        }
        if (cmp == 0) {
            return Decision.IDEMPOTENT_REPLAY;
        }
        return Decision.STALE;
    }

    int compareTuple(Instant tsA, UUID deviceA, Instant tsB, UUID deviceB) {
        int tsCmp = tsA.compareTo(tsB);
        if (tsCmp != 0) {
            return tsCmp;
        }
        return deviceA.toString().compareTo(deviceB.toString());
    }
}
