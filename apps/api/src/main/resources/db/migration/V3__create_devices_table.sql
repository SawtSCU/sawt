-- devices: Registered client devices per user
CREATE TABLE devices (
    id           UUID PRIMARY KEY,
    user_id      UUID         NOT NULL,
    device_id    UUID         NOT NULL,
    platform     VARCHAR(16)  NOT NULL,
    name         VARCHAR(120),
    push_token   VARCHAR(512),
    last_seen_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at   TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_devices_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT uq_devices_user_device UNIQUE (user_id, device_id)
);

CREATE INDEX idx_devices_user_id ON devices (user_id);
