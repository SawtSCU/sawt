-- V15: Add staged account deletion lifecycle columns to users
ALTER TABLE users
    ADD COLUMN status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    ADD COLUMN delete_after TIMESTAMPTZ;

ALTER TABLE users
    ADD CONSTRAINT ck_users_status
        CHECK (status IN ('ACTIVE', 'PENDING_DELETION')),
    ADD CONSTRAINT ck_users_delete_after
        CHECK (
            (status = 'ACTIVE' AND delete_after IS NULL)
            OR (status = 'PENDING_DELETION' AND delete_after IS NOT NULL)
        );

CREATE INDEX idx_users_pending_deletion
    ON users (delete_after)
    WHERE status = 'PENDING_DELETION';
