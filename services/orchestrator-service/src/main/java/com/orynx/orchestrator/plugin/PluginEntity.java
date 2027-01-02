package com.orynx.orchestrator.plugin;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "plugins",
        uniqueConstraints = @UniqueConstraint(name = "uk_plugins_key_ver", columnNames = {"plugin_key", "version"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PluginEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "plugin_key", nullable = false, length = 64, updatable = false)
    private String pluginKey;

    @Column(name = "version", nullable = false, length = 32, updatable = false)
    private String version;

    @Column(name = "org_ref_id")
    private Long orgRefId;

    @Column(name = "display_name", nullable = false, length = 120)
    private String displayName;

    @Column(name = "description", length = 1000)
    private String description;

    @Column(name = "visibility", nullable = false, length = 24)
    private String visibility;

    @Column(name = "trust_tier", nullable = false, length = 24)
    private String trustTier;

    @Column(name = "required_runtime_type", length = 32)
    private String requiredRuntimeType;

    @Column(name = "permissions_json", nullable = false, columnDefinition = "TEXT")
    private String permissionsJson;

    @Column(name = "capabilities_json", nullable = false, columnDefinition = "TEXT")
    private String capabilitiesJson;

    @Column(name = "manifest_json", nullable = false, columnDefinition = "TEXT")
    private String manifestJson;

    @Column(name = "manifest_sha256", nullable = false, length = 64)
    private String manifestSha256;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Column(name = "created_by_user_id", nullable = false, updatable = false)
    private Long createdByUserId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
