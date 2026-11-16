package com.sawt.user;

import com.sawt.common.exception.ApiException;
import com.sawt.user.dto.SetupStep;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.UUID;

/**
 * 1:1 onboarding state-machine entity mapped to {@code setup_progress}.
 * Tracks the user's current onboarding step and completion timestamps across the required
 * sequence: {@code CONNECTION -> CALIBRATION -> EMERGENCY_SETUP -> PHONE_COMPATIBILITY -> COMPLETED}.
 */
@Entity
@Table(name = "setup_progress")
@EntityListeners(AuditingEntityListener.class)
class SetupProgress {

    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "current_step", nullable = false, length = 32)
    private SetupStep currentStep;

    @Column(name = "connection_completed_at")
    private Instant connectionCompletedAt;

    @Column(name = "calibration_completed_at")
    private Instant calibrationCompletedAt;

    @Column(name = "emergency_setup_completed_at")
    private Instant emergencySetupCompletedAt;

    @Column(name = "phone_compatibility_completed_at")
    private Instant phoneCompatibilityCompletedAt;

    @Column(name = "updated_at", nullable = false)
    @LastModifiedDate
    private Instant updatedAt;

    protected SetupProgress() {}

    SetupProgress(UUID userId) {
        this.userId = userId;
        this.currentStep = SetupStep.CONNECTION;
        this.updatedAt = Instant.now();
    }

    /**
     * Completes an onboarding step, recording its timestamp and advancing the state machine.
     * <p>
     * Re-submitting an already completed step is idempotent and preserves the original completion timestamp.
     * Attempting to skip ahead to a future step throws an {@link ApiException}.
     *
     * @param requested step being completed
     * @param now timestamp of completion
     * @throws ApiException if the requested step cannot be completed from the current state
     */
    void completeStep(SetupStep requested, Instant now) {
        if (!currentStep.canComplete(requested)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_SETUP_STEP",
                    "Setup steps must be completed in order: CONNECTION -> CALIBRATION -> EMERGENCY_SETUP -> PHONE_COMPATIBILITY."
            );
        }

        switch (requested) {
            case CONNECTION -> {
                if (connectionCompletedAt == null) connectionCompletedAt = now;
            }
            case CALIBRATION -> {
                if (calibrationCompletedAt == null) calibrationCompletedAt = now;
            }
            case EMERGENCY_SETUP -> {
                if (emergencySetupCompletedAt == null) emergencySetupCompletedAt = now;
            }
            case PHONE_COMPATIBILITY -> {
                if (phoneCompatibilityCompletedAt == null) phoneCompatibilityCompletedAt = now;
            }
            case COMPLETED -> throw new IllegalStateException("Unreachable: COMPLETED is rejected by canComplete");
        }

        // Only advance the state machine forward when finishing the active current step
        if (requested == currentStep) {
            currentStep = currentStep.next();
        }
    }

    Instant getConnectionCompletedAt() { return connectionCompletedAt; }
    Instant getCalibrationCompletedAt() { return calibrationCompletedAt; }
    Instant getEmergencySetupCompletedAt() { return emergencySetupCompletedAt; }
    Instant getPhoneCompatibilityCompletedAt() { return phoneCompatibilityCompletedAt; }
    UUID getUserId() { return userId; }
    SetupStep getCurrentStep() { return currentStep; }
}
