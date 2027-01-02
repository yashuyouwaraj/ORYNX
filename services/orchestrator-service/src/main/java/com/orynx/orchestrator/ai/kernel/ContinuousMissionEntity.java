package com.orynx.orchestrator.ai.kernel;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "continuous_missions",
        uniqueConstraints = @UniqueConstraint(name = "uk_continuous_missions_mid", columnNames = {"mission_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ContinuousMissionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "mission_id", nullable = false, length = 128, updatable = false)
    private String missionId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Column(name = "org_ref_id")
    private Long orgRefId;

    @Column(name = "schedule_id")
    private Long scheduleId;

    @Column(name = "cron_expression", nullable = false, length = 128)
    private String cronExpression;

    @Column(name = "max_runs", nullable = false)
    private int maxRuns;

    @Column(name = "runs_completed", nullable = false)
    private int runsCompleted;

    @Column(name = "deadline_at")
    private Long deadlineAt;

    @Column(name = "status", nullable = false, length = 24)
    private String status;

    @Column(name = "last_idempotency_key", length = 128)
    private String lastIdempotencyKey;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
