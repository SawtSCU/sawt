-- one_time_tokens: 10-minute single-use email verification & password reset tokens
CREATE TABLE one_time_tokens (
    id         UUID PRIMARY KEY,
    user_id    UUID        NOT NULL,
    type       VARCHAR(32) NOT NULL,
    token_hash VARCHAR(64) NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    used_at    TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_one_time_tokens_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT uq_one_time_tokens_hash UNIQUE (token_hash)
);

CREATE INDEX idx_one_time_tokens_user_type ON one_time_tokens (user_id, type);
