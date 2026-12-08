package com.sawt.sync;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

@Component
class PhraseGroupHandler extends AbstractSyncEntityHandler<PhraseGroup> {

    private static final int MAX_LIVE_GROUPS = 50;

    private final PhraseGroupRepository repository;

    PhraseGroupHandler(PhraseGroupRepository repository, LwwResolver lwwResolver) {
        super(repository, lwwResolver);
        this.repository = repository;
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
    protected long countLive(UUID userId) {
        return repository.countByUserIdAndDeletedAtIsNull(userId);
    }

    @Override
    protected PhraseGroup newLive(UUID id, UUID userId, JsonNode data, Instant clampedTs, UUID deviceId, Instant serverNow) {
        String name = requireText(data, "name", 1, 80);
        int sortOrder = optionalInt(data, "sortOrder", 0);
        return new PhraseGroup(id, userId, name, sortOrder, clampedTs, deviceId, serverNow);
    }

    @Override
    protected void updateLive(PhraseGroup existing, JsonNode data, Instant clampedTs, UUID deviceId, Instant serverNow) {
        String name = requireText(data, "name", 1, 80);
        int sortOrder = optionalInt(data, "sortOrder", 0);
        existing.updateLive(name, sortOrder, clampedTs, deviceId, serverNow);
    }

    @Override
    protected PhraseGroup newTombstone(UUID id, UUID userId, Instant clampedTs, UUID deviceId, Instant serverNow) {
        PhraseGroup group = new PhraseGroup(id, userId, "deleted", 0, clampedTs, deviceId, serverNow);
        group.markTombstone(clampedTs, deviceId, serverNow);
        return group;
    }
}
