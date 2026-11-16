package com.sawt.user.dto;

/**
 * Onboarding state machine. Declaration order defines the only legal sequence.
 */
public enum SetupStep {
    CONNECTION,
    CALIBRATION,
    EMERGENCY_SETUP,
    PHONE_COMPATIBILITY,
    COMPLETED;

    /** The state reached after finishing this one. COMPLETED is terminal. */
    public SetupStep next() {
        return this == COMPLETED ? COMPLETED : values()[ordinal() + 1];
    }

    /**
     * Whether {@code requested} may be submitted while in this state:
     * the current or an earlier step (idempotent), never a later step, never COMPLETED.
     */
    public boolean canComplete(SetupStep requested) {
        return requested != COMPLETED && requested.ordinal() <= this.ordinal();
    }
}
