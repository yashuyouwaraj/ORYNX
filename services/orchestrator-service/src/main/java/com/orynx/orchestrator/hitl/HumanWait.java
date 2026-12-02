package com.orynx.orchestrator.hitl;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "human_waits",
        indexes = {
                @Index(name = "idx_human_waits_user_status", columnList = "user_id, status, created_at, id"),
                @Index(name = "idx_human_waits_exec_status", columnList = "execution_id, status")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class HumanWait {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Column(name = "workflow_id", nullable = false, updatable = false)
    private Long workflowId;

    @Column(name = "execution_id", nullable = false, updatable = false)
    private Long executionId;

    @Column(name = "task_key", length = 64, updatable = false)
    private String taskKey;

    @Enumerated(EnumType.STRING)
    @Column(name = "wait_type", nullable = false, length = 32, updatable = false)
    private HumanWaitType waitType;

    @Column(name = "prompt", nullable = false, length = 1000)
    private String prompt;

    @Column(name = "expected_signal_name", length = 64, updatable = false)
    private String expectedSignalName;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    @Builder.Default
    private HumanWaitStatus status = HumanWaitStatus.PENDING;

    @Column(name = "decision_payload_json", columnDefinition = "TEXT")
    private String decisionPayloadJson;

    @Column(name = "decision_comment", length = 1000)
    private String decisionComment;

    @Column(name = "responded_by_user_id")
    private Long respondedByUserId;

    @Column(name = "responded_by_email", length = 255)
    private String respondedByEmail;

    @Column(name = "responded_at")
    private Long respondedAt;

    @Column(name = "expires_at")
    private Long expiresAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "resume_dispatch_status", nullable = false, length = 32)
    @Builder.Default
    private ResumeDispatchStatus resumeDispatchStatus = ResumeDispatchStatus.NOT_REQUIRED;

    @Column(name = "resume_failure_reason", length = 500)
    private String resumeFailureReason;

    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Long version = 0L;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
