-- V17: Add nullable user_id soft reference to event_outbox for erasure cleanup
ALTER TABLE event_outbox
    ADD COLUMN user_id UUID;

CREATE INDEX idx_event_outbox_user_id
    ON event_outbox (user_id)
    WHERE user_id IS NOT NULL AND status = 'PENDING';
