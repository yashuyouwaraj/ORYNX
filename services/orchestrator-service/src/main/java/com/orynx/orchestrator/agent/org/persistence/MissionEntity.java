package com.orynx.orchestrator.agent.org.persistence;

import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.MissionLifecycleState;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "missions",
        uniqueConstraints = @UniqueConstraint(name = "uk_missions_mission_id", columnNames = "mission_id"),
        indexes = {
                @Index(name = "idx_missions_user_state", columnList = "user_id, state, id"),
                @Index(name = "idx_missions_org_user_state", columnList = "org_ref_id, user_id, state, id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MissionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "mission_id", nullable = false, length = 64)
    private String missionId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "org_ref_id", updatable = false)
    private Long orgRefId;

    @Column(name = "workflow_id")
    private Long workflowId;

    @Enumerated(EnumType.STRING)
    @Column(name = "state", nullable = false, length = 32)
    @Builder.Default
    private MissionLifecycleState state = MissionLifecycleState.DRAFT;

    @Column(name = "current_plan_version", nullable = false)
    @Builder.Default
    private Integer currentPlanVersion = 0;

    @Column(name = "executing_plan_version")
    private Integer executingPlanVersion;

    @Column(name = "generation", nullable = false)
    @Builder.Default
    private Long generation = 1L;

    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Long version = 0L;

    @Column(name = "last_reason", columnDefinition = "TEXT")
    private String lastReason;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
