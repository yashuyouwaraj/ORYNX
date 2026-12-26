package com.orynx.orchestrator.enterprise.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface EnterpriseWorkspaceRepository extends JpaRepository<EnterpriseWorkspaceEntity, Long> {
    List<EnterpriseWorkspaceEntity> findByOrgRefIdOrderByCreatedAtAsc(Long orgRefId);
    Optional<EnterpriseWorkspaceEntity> findByOrgRefIdAndWorkspaceKey(Long orgRefId, String workspaceKey);
}
