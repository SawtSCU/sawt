package com.sawt.user;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

interface SetupProgressRepository extends JpaRepository<SetupProgress, UUID> {
}
