package com.orynx.orchestrator.plugin;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface PluginRepository extends JpaRepository<PluginEntity, Long> {
    boolean existsByPluginKeyAndVersion(String pluginKey, String version);
    Optional<PluginEntity> findByPluginKeyAndVersion(String pluginKey, String version);
    List<PluginEntity> findByPluginKeyOrderByCreatedAtDescIdDesc(String pluginKey);
    List<PluginEntity> findAllByOrderByPluginKeyAscCreatedAtDesc();
}
