package com.sawt.user;

import com.sawt.user.dto.SetupStep;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.springframework.data.annotation.LastModifiedDate;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "setup_progress")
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

    UUID getUserId() { return userId; }
    SetupStep getCurrentStep() { return currentStep; }
}
