package com.orynx.orchestrator.capability;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "capabilities",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_capability_key_version", columnNames = {"capability_key", "version"})
        },
        indexes = {
                @Index(name = "idx_capabilities_status_category", columnList = "status, category, capability_key"),
                @Index(name = "idx_capabilities_key_created", columnList = "capability_key, created_at, id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Capability {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "capability_key", nullable = false, length = 64, updatable = false)
    private String capabilityKey;

    @Column(name = "version", nullable = false, length = 32, updatable = false)
    private String version;

    @Column(name = "display_name", nullable = false, length = 120)
    private String displayName;

    @Column(name = "description", length = 1000)
    private String description;

    @Column(name = "category", nullable = false, length = 40)
    private String category;

    @Column(name = "execution_type", nullable = false, length = 40)
    private String executionType;

    @Column(name = "input_schema_json", columnDefinition = "TEXT")
    private String inputSchemaJson;

    @Column(name = "output_schema_json", columnDefinition = "TEXT")
    private String outputSchemaJson;

    @Column(name = "metadata_json", columnDefinition = "TEXT")
    private String metadataJson;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    @Builder.Default
    private CapabilityStatus status = CapabilityStatus.ACTIVE;

    @Column(name = "deprecated_reason", length = 500)
    private String deprecatedReason;

    @Column(name = "deprecated_at")
    private Long deprecatedAt;

    @Column(name = "created_by_user_id", updatable = false)
    private Long createdByUserId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
