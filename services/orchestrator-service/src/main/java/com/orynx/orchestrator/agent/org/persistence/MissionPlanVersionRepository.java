package com.orynx.orchestrator.agent.org.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface MissionPlanVersionRepository extends JpaRepository<MissionPlanVersionEntity, Long> {
    List<MissionPlanVersionEntity> findByMissionRefIdOrderByVersionNumberAsc(Long missionRefId);

    Optional<MissionPlanVersionEntity> findByMissionRefIdAndVersionNumber(Long missionRefId, Integer versionNumber);
}
