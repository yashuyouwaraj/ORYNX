package com.orynx.orchestrator.schedule;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "schedule_executions",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_sched_exec_logical_key", columnNames = {"logical_dispatch_key"})
        },
        indexes = {
                @Index(name = "idx_sched_exec_schedule_ts", columnList = "schedule_id, scheduled_fire_at, id"),
                @Index(name = "idx_sched_exec_workflow_id", columnList = "workflow_id, id"),
                @Index(name = "idx_sched_exec_lease", columnList = "dispatch_status, dispatch_lease_until, id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ScheduleExecution {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "schedule_id")
    private Long scheduleId;

    @Column(name = "workflow_id", nullable = false)
    private Long workflowId;

    @Column(name = "execution_id")
    private Long executionId;

    @Column(name = "resolved_version_id")
    private Long resolvedVersionId;

    @Column(name = "resolved_version_number")
    private Integer resolvedVersionNumber;

    @Column(name = "scheduled_fire_at", nullable = false)
    private Long scheduledFireAt;

    @Column(name = "logical_dispatch_key", nullable = false, length = 160)
    private String logicalDispatchKey;

    @Column(name = "schedule_generation", nullable = false)
    private Long scheduleGeneration;

    @Enumerated(EnumType.STRING)
    @Column(name = "dispatch_status", nullable = false, length = 32)
    private ScheduleDispatchStatus dispatchStatus;

    @Column(name = "actual_dispatch_at")
    private Long actualDispatchAt;

    @Column(name = "scheduler_lateness_ms")
    private Long schedulerLatenessMs;

    @Column(name = "missed_fire_handled", nullable = false)
    @Builder.Default
    private Boolean missedFireHandled = false;

    @Column(name = "failure_reason", length = 512)
    private String failureReason;

    @Column(name = "claim_instance_id", length = 128)
    private String claimInstanceId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    // Dispatch durability fields added in V18
    @Column(name = "dispatch_lease_until")
    private Long dispatchLeaseUntil;

    @Column(name = "dispatch_claim_token", length = 64)
    private String dispatchClaimToken;

    @Column(name = "attempt_count", nullable = false)
    @Builder.Default
    private Integer attemptCount = 0;

    @Column(name = "max_attempts", nullable = false)
    @Builder.Default
    private Integer maxAttempts = 5;
}
