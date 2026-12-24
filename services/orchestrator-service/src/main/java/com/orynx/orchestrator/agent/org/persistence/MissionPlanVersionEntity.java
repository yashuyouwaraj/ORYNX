package com.orynx.orchestrator.agent.org.persistence;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "mission_plan_versions",
        uniqueConstraints = @UniqueConstraint(name = "uk_mission_plan_ver_num", columnNames = {"mission_ref_id", "version_number"}),
        indexes = @Index(name = "idx_mission_plan_ver_mission", columnList = "mission_id, version_number")
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MissionPlanVersionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "mission_ref_id", nullable = false)
    private Long missionRefId;

    @Column(name = "mission_id", nullable = false, length = 64)
    private String missionId;

    @Column(name = "workflow_id")
    private Long workflowId;

    @Column(name = "version_number", nullable = false)
    private Integer versionNumber;

    @Column(name = "plan_json", nullable = false, columnDefinition = "TEXT")
    private String planJson;

    @Column(name = "plan_hash", nullable = false, length = 64)
    private String planHash;

    @Column(name = "reason", columnDefinition = "TEXT")
    private String reason;

    @Column(name = "created_by_user_id", nullable = false)
    private Long createdByUserId;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;

    @Column(name = "approved", nullable = false)
    @Builder.Default
    private Boolean approved = false;

    @Column(name = "approved_by_user_id")
    private Long approvedByUserId;

    @Column(name = "approved_at")
    private Long approvedAt;

    @Column(name = "rolled_back", nullable = false)
    @Builder.Default
    private Boolean rolledBack = false;

    @Column(name = "source_version")
    private Integer sourceVersion;
}
