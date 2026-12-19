package com.sawt.sync.favoritephrase;

import com.sawt.sync.AbstractSyncEntityHandler;
import com.sawt.sync.LwwResolver;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

@Component
class FavoritePhraseHandler extends AbstractSyncEntityHandler<FavoritePhrase> {

    private static final int MAX_LIVE_PHRASES = 500;

    FavoritePhraseHandler(FavoritePhraseRepository repository, LwwResolver lwwResolver) {
        super(repository, lwwResolver);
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
    protected FavoritePhrase newEmpty() {
        return new FavoritePhrase();
    }

    @Override
    protected void applyData(FavoritePhrase entity, JsonNode data) {
        UUID groupId = optionalUuid(data, "groupId");
        String text = requireText(data, "text", 1, 500);
        boolean quickCall = optionalBoolean(data, "quickCall", false);
        int sortOrder = optionalInt(data, "sortOrder", 0);
        entity.applyFields(groupId, text, quickCall, sortOrder);
    }

    @Override
    protected void applyTombstoneDefaults(FavoritePhrase entity) {
        entity.applyFields(null, "deleted", false, 0);
    }
}
