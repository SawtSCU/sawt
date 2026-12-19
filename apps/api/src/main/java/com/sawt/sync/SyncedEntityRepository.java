package com.sawt.sync;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.NoRepositoryBean;

import java.util.UUID;

@NoRepositoryBean
public interface SyncedEntityRepository<E extends SyncedEntity> extends JpaRepository<E, UUID> {

    long countByUserIdAndDeletedAtIsNull(UUID userId);
}
