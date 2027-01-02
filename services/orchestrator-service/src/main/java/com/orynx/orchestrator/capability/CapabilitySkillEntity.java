package com.orynx.orchestrator.capability;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "capability_skills",
        uniqueConstraints = @UniqueConstraint(name = "uk_cap_skills_key_ver", columnNames = {"skill_key", "version"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CapabilitySkillEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "skill_key", nullable = false, length = 64, updatable = false)
    private String skillKey;

    @Column(name = "capability_key", nullable = false, length = 64)
    private String capabilityKey;

    @Column(name = "version", nullable = false, length = 32, updatable = false)
    private String version;

    @Column(name = "display_name", nullable = false, length = 120)
    private String displayName;

    @Column(name = "tool_key", nullable = false, length = 64)
    private String toolKey;

    @Column(name = "required_runtime_capability", nullable = false, length = 64)
    private String requiredRuntimeCapability;

    @Column(name = "preferred_runtime_type", length = 32)
    private String preferredRuntimeType;

    @Column(name = "risk_level", nullable = false, length = 16)
    private String riskLevel;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Column(name = "metadata_json", columnDefinition = "TEXT")
    private String metadataJson;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
