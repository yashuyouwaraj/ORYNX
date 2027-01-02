package com.orynx.orchestrator.ai.kernel;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface MissionReflectionRepository extends JpaRepository<MissionReflectionEntity, Long> {
    List<MissionReflectionEntity> findByUserIdAndMissionIdOrderByCreatedAtDescIdDesc(Long userId, String missionId);
}
