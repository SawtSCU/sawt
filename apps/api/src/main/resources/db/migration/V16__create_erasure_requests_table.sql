-- V16: erasure_requests deletion ledger (no FK to users; zero PII)
CREATE TABLE erasure_requests (
    id             UUID PRIMARY KEY,
    user_ref       UUID        NOT NULL,
    requested_by   VARCHAR(16) NOT NULL,
    status         VARCHAR(16) NOT NULL,
    delete_after   TIMESTAMPTZ NOT NULL,
    steps          JSONB       NOT NULL DEFAULT '{}'::jsonb,
    failure_reason TEXT,
    requested_at   TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    started_at     TIMESTAMPTZ,
    completed_at   TIMESTAMPTZ,
    CONSTRAINT ck_erasure_requests_status
        CHECK (status IN ('SCHEDULED', 'CANCELLED', 'IN_PROGRESS', 'COMPLETED', 'FAILED')),
    CONSTRAINT ck_erasure_requests_actor
        CHECK (requested_by IN ('USER', 'ADMIN'))
);

CREATE INDEX idx_erasure_requests_user_ref
    ON erasure_requests (user_ref);

CREATE UNIQUE INDEX uq_erasure_requests_active
    ON erasure_requests (user_ref)
    WHERE status IN ('SCHEDULED', 'IN_PROGRESS');

CREATE INDEX idx_erasure_requests_status
    ON erasure_requests (status, requested_at)
    WHERE status IN ('SCHEDULED', 'IN_PROGRESS', 'FAILED');
