-- event_outbox: transactional outbox for integration events (no FK; infrastructure table)
CREATE TABLE event_outbox (
    id              UUID PRIMARY KEY,
    event_type      VARCHAR(64)  NOT NULL,
    routing_key     VARCHAR(128) NOT NULL,
    payload         JSONB,
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    attempts        INT          NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_error      TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    sent_at         TIMESTAMPTZ
);

CREATE INDEX idx_event_outbox_status_next ON event_outbox (status, next_attempt_at);
