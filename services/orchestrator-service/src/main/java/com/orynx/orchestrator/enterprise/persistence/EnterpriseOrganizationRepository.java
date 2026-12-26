package com.orynx.orchestrator.enterprise.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface EnterpriseOrganizationRepository extends JpaRepository<EnterpriseOrganizationEntity, Long> {
    Optional<EnterpriseOrganizationEntity> findByOrgKey(String orgKey);
    boolean existsByOrgKey(String orgKey);
}
