-- phrase_groups: User-defined phrase categories for organizing favorite phrases (Phase 2)
CREATE TABLE phrase_groups (
    id                      UUID        PRIMARY KEY,
    user_id                 UUID        NOT NULL,
    name                    VARCHAR(80) NOT NULL,
    sort_order              INTEGER     NOT NULL DEFAULT 0,
    client_updated_at       TIMESTAMPTZ NOT NULL,
    deleted_at              TIMESTAMPTZ,
    last_modified_device_id UUID        NOT NULL,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_phrase_groups_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT ck_phrase_groups_name CHECK (length(name) BETWEEN 1 AND 80)
);

CREATE INDEX idx_phrase_groups_user_id ON phrase_groups (user_id);
