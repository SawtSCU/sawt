-- emergency_contacts: Caregiver/family SOS contacts; PII wiped immediately on tombstone (Phase 2)
CREATE TABLE emergency_contacts (
    id                      UUID         PRIMARY KEY,
    user_id                 UUID         NOT NULL,
    name                    VARCHAR(120),
    phone                   VARCHAR(32),
    priority                INTEGER      NOT NULL DEFAULT 0,
    client_updated_at       TIMESTAMPTZ  NOT NULL,
    deleted_at              TIMESTAMPTZ,
    last_modified_device_id UUID         NOT NULL,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at              TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_emergency_contacts_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT ck_emergency_contacts_live CHECK (
        (deleted_at IS NULL AND name IS NOT NULL AND phone IS NOT NULL)
        OR (deleted_at IS NOT NULL AND name IS NULL AND phone IS NULL)
    )
);

CREATE INDEX idx_emergency_contacts_user_id ON emergency_contacts (user_id);
