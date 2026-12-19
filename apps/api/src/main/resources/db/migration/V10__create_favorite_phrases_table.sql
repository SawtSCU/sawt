-- favorite_phrases: Saved sign/speech phrases with soft reference to phrase_groups (Phase 2)
CREATE TABLE favorite_phrases (
    id                      UUID         PRIMARY KEY,
    user_id                 UUID         NOT NULL,
    group_id                UUID,
    text                    VARCHAR(500) NOT NULL,
    quick_call              BOOLEAN      NOT NULL DEFAULT FALSE,
    sort_order              INTEGER      NOT NULL DEFAULT 0,
    client_updated_at       TIMESTAMPTZ  NOT NULL,
    deleted_at              TIMESTAMPTZ,
    last_modified_device_id UUID         NOT NULL,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at              TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_favorite_phrases_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT ck_favorite_phrases_text CHECK (length(text) BETWEEN 1 AND 500)
);

CREATE INDEX idx_favorite_phrases_user_id ON favorite_phrases (user_id);
CREATE INDEX idx_favorite_phrases_group ON favorite_phrases (user_id, group_id) WHERE group_id IS NOT NULL;
