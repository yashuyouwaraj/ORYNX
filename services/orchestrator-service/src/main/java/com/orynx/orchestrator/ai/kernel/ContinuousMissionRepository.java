package com.orynx.orchestrator.ai.kernel;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ContinuousMissionRepository extends JpaRepository<ContinuousMissionEntity, Long> {
    Optional<ContinuousMissionEntity> findByMissionId(String missionId);
}
