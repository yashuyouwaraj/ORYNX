package com.orynx.orchestrator.artifact;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "mission_artifacts",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_mission_artifacts_aid", columnNames = {"artifact_id"}),
                @UniqueConstraint(name = "uk_mission_artifacts_storage_key", columnNames = {"storage_key"})
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ArtifactEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "artifact_id", nullable = false, length = 64, updatable = false)
    private String artifactId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Column(name = "org_ref_id")
    private Long orgRefId;

    @Column(name = "mission_id", length = 128)
    private String missionId;

    @Column(name = "workflow_id")
    private Long workflowId;

    @Column(name = "execution_id")
    private Long executionId;

    @Column(name = "task_key", length = 128)
    private String taskKey;

    @Column(name = "file_name", nullable = false, length = 255)
    private String fileName;

    @Column(name = "content_type", nullable = false, length = 128)
    private String contentType;

    @Column(name = "size_bytes", nullable = false)
    private Long sizeBytes;

    @Column(name = "sha256_hex", nullable = false, length = 64)
    private String sha256Hex;

    @Column(name = "storage_backend", nullable = false, length = 32)
    private String storageBackend;

    @Column(name = "storage_key", nullable = false, length = 512, updatable = false)
    private String storageKey;

    @Column(name = "retention_days", nullable = false)
    private Integer retentionDays;

    @Column(name = "expires_at")
    private Long expiresAt;

    @Column(name = "metadata_json", columnDefinition = "TEXT")
    private String metadataJson;

    @Column(name = "deleted_at")
    private Long deletedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
