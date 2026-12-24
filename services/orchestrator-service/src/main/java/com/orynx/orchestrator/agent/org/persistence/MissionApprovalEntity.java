package com.orynx.orchestrator.agent.org.persistence;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "mission_approvals",
        uniqueConstraints = @UniqueConstraint(name = "uk_mission_approvals_aid", columnNames = "approval_id"),
        indexes = @Index(name = "idx_mission_approvals_lookup", columnList = "tenant_id, mission_id, task_key, plan_version")
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MissionApprovalEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "approval_id", nullable = false, length = 64)
    private String approvalId;

    @Column(name = "mission_ref_id", nullable = false)
    private Long missionRefId;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "mission_id", nullable = false, length = 64)
    private String missionId;

    @Column(name = "workflow_id")
    private Long workflowId;

    @Column(name = "plan_version", nullable = false)
    private Integer planVersion;

    @Column(name = "task_key", nullable = false, length = 64)
    private String taskKey;

    @Column(name = "operation", nullable = false, length = 64)
    private String operation;

    @Column(name = "action_hash", nullable = false, length = 64)
    private String actionHash;

    @Column(name = "approved_by_user_id", nullable = false)
    private Long approvedByUserId;

    @Column(name = "approved_at", nullable = false)
    private Long approvedAt;

    @Column(name = "expires_at", nullable = false)
    private Long expiresAt;

    @Column(name = "revoked", nullable = false)
    @Builder.Default
    private Boolean revoked = false;
}
