package com.sawt.sync;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

interface PhraseGroupRepository extends JpaRepository<PhraseGroup, UUID> {
    long countByUserIdAndDeletedAtIsNull(UUID userId);
}
