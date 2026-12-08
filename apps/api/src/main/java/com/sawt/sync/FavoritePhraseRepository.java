package com.sawt.sync;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

interface FavoritePhraseRepository extends JpaRepository<FavoritePhrase, UUID> {
    long countByUserIdAndDeletedAtIsNull(UUID userId);
}
