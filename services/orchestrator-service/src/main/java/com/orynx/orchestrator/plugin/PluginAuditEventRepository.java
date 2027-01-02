package com.orynx.orchestrator.plugin;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface PluginAuditEventRepository extends JpaRepository<PluginAuditEventEntity, Long> {
    List<PluginAuditEventEntity> findByPluginKeyOrderByCreatedAtDescIdDesc(String pluginKey);
}
