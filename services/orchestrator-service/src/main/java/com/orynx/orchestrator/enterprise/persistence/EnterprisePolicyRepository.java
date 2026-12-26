package com.orynx.orchestrator.enterprise.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface EnterprisePolicyRepository extends JpaRepository<EnterprisePolicyEntity, Long> {
    Optional<EnterprisePolicyEntity> findByOrgRefId(Long orgRefId);
}
