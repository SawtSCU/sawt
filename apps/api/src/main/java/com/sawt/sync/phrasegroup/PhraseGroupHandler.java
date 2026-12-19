package com.sawt.sync.phrasegroup;

import com.sawt.sync.AbstractSyncEntityHandler;
import com.sawt.sync.LwwResolver;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
class PhraseGroupHandler extends AbstractSyncEntityHandler<PhraseGroup> {

    private static final int MAX_LIVE_GROUPS = 50;

    PhraseGroupHandler(PhraseGroupRepository repository, LwwResolver lwwResolver) {
        super(repository, lwwResolver);
    }

    @Override
    public String entityName() {
        return "phrase_groups";
    }

    @Override
    protected int liveCap() {
        return MAX_LIVE_GROUPS;
    }

    @Override
    protected PhraseGroup newEmpty() {
        return new PhraseGroup();
    }

    @Override
    protected void applyData(PhraseGroup entity, JsonNode data) {
        String name = requireText(data, "name", 1, 80);
        int sortOrder = optionalInt(data, "sortOrder", 0);
        entity.applyFields(name, sortOrder);
    }

    @Override
    protected void applyTombstoneDefaults(PhraseGroup entity) {
        entity.applyFields("deleted", 0);
    }
}
