-- processed_email_events: shared deduplication table for idempotent email consumption across API instances
CREATE TABLE processed_email_events (
    event_id     UUID        PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_processed_email_events_processed_at ON processed_email_events (processed_at);
