-- setup_progress: 1:1 sequential onboarding state machine
CREATE TABLE setup_progress (
    user_id                          UUID PRIMARY KEY,
    current_step                     VARCHAR(32) NOT NULL DEFAULT 'CONNECTION',
    connection_completed_at          TIMESTAMPTZ,
    calibration_completed_at         TIMESTAMPTZ,
    emergency_setup_completed_at     TIMESTAMPTZ,
    phone_compatibility_completed_at TIMESTAMPTZ,
    updated_at                       TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_setup_progress_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
);
