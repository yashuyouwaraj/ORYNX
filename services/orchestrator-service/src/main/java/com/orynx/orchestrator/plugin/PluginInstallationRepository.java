package com.orynx.orchestrator.plugin;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface PluginInstallationRepository extends JpaRepository<PluginInstallationEntity, Long> {
    Optional<PluginInstallationEntity> findByPluginKeyAndUserIdAndOrgRefId(
            String pluginKey, Long userId, Long orgRefId
    );
}
