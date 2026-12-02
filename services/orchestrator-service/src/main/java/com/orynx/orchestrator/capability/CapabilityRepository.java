package com.orynx.orchestrator.capability;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.List;
import java.util.Optional;

public interface CapabilityRepository extends JpaRepository<Capability, Long>, JpaSpecificationExecutor<Capability> {

    Optional<Capability> findByCapabilityKeyAndVersion(String capabilityKey, String version);

    boolean existsByCapabilityKeyAndVersion(String capabilityKey, String version);

    List<Capability> findByCapabilityKeyAndStatus(String capabilityKey, CapabilityStatus status);
}
