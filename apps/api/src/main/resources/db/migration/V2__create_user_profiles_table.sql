-- user_profiles: 1:1 personal details & onboarding language preferences
CREATE TABLE user_profiles (
    user_id               UUID PRIMARY KEY,
    first_name            VARCHAR(50)  NOT NULL,
    last_name             VARCHAR(50)  NOT NULL,
    picture_url           VARCHAR(512) NOT NULL,
    arabic_audio_language VARCHAR(16),
    sign_language_dialect VARCHAR(32),
    interface_language    VARCHAR(8),
    updated_at            TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_user_profiles_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
);
