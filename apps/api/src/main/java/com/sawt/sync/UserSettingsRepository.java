package com.sawt.sync;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

interface UserSettingsRepository extends JpaRepository<UserSettings, UUID> {
}
