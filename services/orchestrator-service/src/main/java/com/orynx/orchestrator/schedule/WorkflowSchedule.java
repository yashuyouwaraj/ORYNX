package com.orynx.orchestrator.schedule;

import com.orynx.orchestrator.workflow.Workflow;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "workflow_schedules",
        indexes = {
                @Index(name = "idx_wf_schedules_user_id", columnList = "user_id, id"),
                @Index(name = "idx_wf_schedules_workflow_id", columnList = "workflow_id, id"),
                @Index(name = "idx_wf_schedules_due_claim", columnList = "enabled, paused, next_fire_at, claim_expires_at")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkflowSchedule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "workflow_id", nullable = false)
    private Workflow workflow;

    @Column(name = "user_id", updatable = false)
    private Long userId;

    @Column(name = "name", nullable = false)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "schedule_type", nullable = false, length = 32)
    @Builder.Default
    private ScheduleType scheduleType = ScheduleType.CRON;

    @Column(name = "cron_expression", nullable = false, length = 128)
    private String cronExpression;

    @Column(name = "timezone", nullable = false, length = 64)
    private String timezone;

    @Column(name = "enabled", nullable = false)
    @Builder.Default
    private Boolean enabled = true;

    @Column(name = "paused", nullable = false)
    @Builder.Default
    private Boolean paused = false;

    @Column(name = "next_fire_at")
    private Long nextFireAt;

    @Column(name = "last_fire_at")
    private Long lastFireAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "version_policy", nullable = false, length = 40)
    @Builder.Default
    private ScheduleVersionPolicy versionPolicy = ScheduleVersionPolicy.CURRENT_VERSION_AT_FIRE_TIME;

    @Column(name = "pinned_version_number")
    private Integer pinnedVersionNumber;

    @Enumerated(EnumType.STRING)
    @Column(name = "missed_fire_policy", nullable = false, length = 32)
    @Builder.Default
    private MissedFirePolicy missedFirePolicy = MissedFirePolicy.SKIP;

    @Enumerated(EnumType.STRING)
    @Column(name = "concurrency_policy", nullable = false, length = 32)
    @Builder.Default
    private ScheduleConcurrencyPolicy concurrencyPolicy = ScheduleConcurrencyPolicy.FORBID_OVERLAPPING;

    @Column(name = "schedule_generation", nullable = false)
    @Builder.Default
    private Long scheduleGeneration = 1L;

    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Long version = 0L;

    @Column(name = "claimed_by", length = 128)
    private String claimedBy;

    @Column(name = "claim_token", length = 64)
    private String claimToken;

    @Column(name = "claim_expires_at")
    private Long claimExpiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;

    @PrePersist
    void onPrePersist() {
        long now = System.currentTimeMillis();
        if (this.createdAt == null) {
            this.createdAt = now;
        }
        if (this.updatedAt == null) {
            this.updatedAt = this.createdAt;
        }
    }

    @PreUpdate
    void onPreUpdate() {
        this.updatedAt = System.currentTimeMillis();
    }
}
