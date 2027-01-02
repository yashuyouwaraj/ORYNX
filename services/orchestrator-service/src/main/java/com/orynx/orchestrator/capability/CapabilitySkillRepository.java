package com.orynx.orchestrator.capability;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface CapabilitySkillRepository extends JpaRepository<CapabilitySkillEntity, Long> {

    List<CapabilitySkillEntity> findByCapabilityKeyAndStatusOrderByCreatedAtDescIdDesc(
            String capabilityKey, String status
    );

    List<CapabilitySkillEntity> findByStatusOrderByCapabilityKeyAscSkillKeyAsc(String status);

    Optional<CapabilitySkillEntity> findBySkillKeyAndVersion(String skillKey, String version);

    boolean existsBySkillKeyAndVersion(String skillKey, String version);
}
