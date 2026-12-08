-- user_settings: Singleton per-user application settings (id = user_id) (Phase 2)
CREATE TABLE user_settings (
    id                        UUID        PRIMARY KEY,
    user_id                   UUID        NOT NULL,
    history_recording_enabled BOOLEAN     NOT NULL DEFAULT FALSE,
    storage_mode              VARCHAR(32) NOT NULL DEFAULT 'TRANSLATED_ONLY',
    haptics_enabled           BOOLEAN     NOT NULL DEFAULT TRUE,
    preferences               JSONB       NOT NULL DEFAULT '{}'::jsonb,
    client_updated_at         TIMESTAMPTZ NOT NULL,
    deleted_at                TIMESTAMPTZ,
    last_modified_device_id   UUID        NOT NULL,
    created_at                TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at                TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_user_settings_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT ck_user_settings_singleton CHECK (id = user_id),
    CONSTRAINT ck_user_settings_storage_mode CHECK (storage_mode IN ('TRANSLATED_ONLY', 'FULL_DIALOGUE')),
    CONSTRAINT ck_user_settings_prefs_size CHECK (pg_column_size(preferences) <= 4096)
);

CREATE INDEX idx_user_settings_user_id ON user_settings (user_id);
