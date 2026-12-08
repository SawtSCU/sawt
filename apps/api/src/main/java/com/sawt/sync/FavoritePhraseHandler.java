package com.sawt.sync;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

@Component
class FavoritePhraseHandler extends AbstractSyncEntityHandler<FavoritePhrase> {

    private static final int MAX_LIVE_PHRASES = 500;

    private final FavoritePhraseRepository repository;

    FavoritePhraseHandler(FavoritePhraseRepository repository, LwwResolver lwwResolver) {
        super(repository, lwwResolver);
        this.repository = repository;
    }

    @Override
    public String entityName() {
        return "favorite_phrases";
    }

    @Override
    protected int liveCap() {
        return MAX_LIVE_PHRASES;
    }

    @Override
    protected long countLive(UUID userId) {
        return repository.countByUserIdAndDeletedAtIsNull(userId);
    }

    @Override
    protected FavoritePhrase newLive(UUID id, UUID userId, JsonNode data, Instant clampedTs, UUID deviceId, Instant serverNow) {
        UUID groupId = optionalUuid(data, "groupId");
        String text = requireText(data, "text", 1, 500);
        boolean quickCall = optionalBoolean(data, "quickCall", false);
        int sortOrder = optionalInt(data, "sortOrder", 0);
        return new FavoritePhrase(id, userId, groupId, text, quickCall, sortOrder, clampedTs, deviceId, serverNow);
    }

    @Override
    protected void updateLive(FavoritePhrase existing, JsonNode data, Instant clampedTs, UUID deviceId, Instant serverNow) {
        UUID groupId = optionalUuid(data, "groupId");
        String text = requireText(data, "text", 1, 500);
        boolean quickCall = optionalBoolean(data, "quickCall", false);
        int sortOrder = optionalInt(data, "sortOrder", 0);
        existing.updateLive(groupId, text, quickCall, sortOrder, clampedTs, deviceId, serverNow);
    }

    @Override
    protected FavoritePhrase newTombstone(UUID id, UUID userId, Instant clampedTs, UUID deviceId, Instant serverNow) {
        FavoritePhrase phrase = new FavoritePhrase(id, userId, null, "deleted", false, 0, clampedTs, deviceId, serverNow);
        phrase.markTombstone(clampedTs, deviceId, serverNow);
        return phrase;
    }
}
