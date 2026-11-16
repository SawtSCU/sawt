package com.sawt.user.dto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SetupStepTest {

    @Test
    @DisplayName("next() follows declaration order and COMPLETED is terminal")
    void nextFollowsOrder() {
        assertThat(SetupStep.CONNECTION.next()).isEqualTo(SetupStep.CALIBRATION);
        assertThat(SetupStep.CALIBRATION.next()).isEqualTo(SetupStep.EMERGENCY_SETUP);
        assertThat(SetupStep.EMERGENCY_SETUP.next()).isEqualTo(SetupStep.PHONE_COMPATIBILITY);
        assertThat(SetupStep.PHONE_COMPATIBILITY.next()).isEqualTo(SetupStep.COMPLETED);
        assertThat(SetupStep.COMPLETED.next()).isEqualTo(SetupStep.COMPLETED);
    }

    @Test
    @DisplayName("Skipping ahead and requesting COMPLETED are rejected")
    void rejectsSkipAndCompleted() {
        assertThat(SetupStep.CONNECTION.canComplete(SetupStep.EMERGENCY_SETUP)).isFalse();
        assertThat(SetupStep.CALIBRATION.canComplete(SetupStep.PHONE_COMPATIBILITY)).isFalse();
        assertThat(SetupStep.PHONE_COMPATIBILITY.canComplete(SetupStep.COMPLETED)).isFalse();
    }

    @Test
    @DisplayName("Current and earlier steps are allowed (idempotent)")
    void allowsCurrentAndEarlier() {
        assertThat(SetupStep.CALIBRATION.canComplete(SetupStep.CALIBRATION)).isTrue();
        assertThat(SetupStep.CALIBRATION.canComplete(SetupStep.CONNECTION)).isTrue();
        assertThat(SetupStep.COMPLETED.canComplete(SetupStep.CONNECTION)).isTrue();
    }
}
