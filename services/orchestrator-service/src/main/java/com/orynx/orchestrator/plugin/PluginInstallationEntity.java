package com.orynx.orchestrator.plugin;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "plugin_installations")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PluginInstallationEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "plugin_id", nullable = false)
    private Long pluginId;

    @Column(name = "plugin_key", nullable = false, length = 64)
    private String pluginKey;

    @Column(name = "plugin_version", nullable = false, length = 32)
    private String pluginVersion;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "org_ref_id")
    private Long orgRefId;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Column(name = "external_actions_authorized", nullable = false)
    private boolean externalActionsAuthorized;

    @Column(name = "config_json", columnDefinition = "TEXT")
    private String configJson;

    @Column(name = "installed_at", nullable = false, updatable = false)
    private Long installedAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
