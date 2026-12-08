-- emergency_config: Singleton per-user SOS configuration (id = user_id) (Phase 2)
CREATE TABLE emergency_config (
    id                      UUID         PRIMARY KEY,
    user_id                 UUID         NOT NULL,
    message_text            VARCHAR(500) NOT NULL DEFAULT '',
    sms_enabled             BOOLEAN      NOT NULL DEFAULT TRUE,
    gps_enabled             BOOLEAN      NOT NULL DEFAULT TRUE,
    countdown_seconds       SMALLINT     NOT NULL DEFAULT 10,
    gesture_enabled         BOOLEAN      NOT NULL DEFAULT TRUE,
    client_updated_at       TIMESTAMPTZ  NOT NULL,
    deleted_at              TIMESTAMPTZ,
    last_modified_device_id UUID         NOT NULL,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at              TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_emergency_config_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT ck_emergency_config_singleton CHECK (id = user_id),
    CONSTRAINT ck_emergency_config_countdown CHECK (countdown_seconds BETWEEN 3 AND 30)
);

CREATE INDEX idx_emergency_config_user_id ON emergency_config (user_id);
