package com.orynx.orchestrator.agent.org.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface MissionApprovalRepository extends JpaRepository<MissionApprovalEntity, Long> {
    List<MissionApprovalEntity> findByMissionRefIdAndRevokedFalse(Long missionRefId);

    List<MissionApprovalEntity> findByMissionRefIdAndTaskKeyInAndRevokedFalse(Long missionRefId, Collection<String> taskKeys);
}
