-- powersync: Logical replication publication for PowerSync WAL streaming (Phase 2)
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_publication WHERE pubname = 'powersync') THEN
        CREATE PUBLICATION powersync FOR TABLE
            phrase_groups,
            favorite_phrases,
            user_settings,
            emergency_config,
            emergency_contacts;
    END IF;
END $$;
