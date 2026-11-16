-- setup_progress: 1:1 sequential onboarding state machine
CREATE TABLE setup_progress (
    user_id                          UUID PRIMARY KEY,
    current_step                     VARCHAR(32) NOT NULL DEFAULT 'CONNECTION',
    connection_completed_at          TIMESTAMP WITH TIME ZONE,
    calibration_completed_at         TIMESTAMP WITH TIME ZONE,
    emergency_setup_completed_at     TIMESTAMP WITH TIME ZONE,
    phone_compatibility_completed_at TIMESTAMP WITH TIME ZONE,
    updated_at                       TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_setup_progress_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
);
