package com.orynx.orchestrator.agent.org.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface MissionEntityRepository extends JpaRepository<MissionEntity, Long> {
    Optional<MissionEntity> findByMissionId(String missionId);

    Optional<MissionEntity> findFirstByWorkflowIdOrderByIdDesc(Long workflowId);
}
