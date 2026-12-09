package com.orynx.orchestrator.form;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(
        name = "form_submissions",
        indexes = {
                @Index(name = "idx_form_submissions_trigger_ts", columnList = "form_trigger_id, submitted_at, id")
        },
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_form_submissions_idemp", columnNames = {"form_trigger_id", "submission_key"})
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FormSubmission {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "form_trigger_id", nullable = false)
    private Long formTriggerId;

    @Column(name = "submission_key", nullable = false, length = 96)
    private String submissionKey;

    @Column(name = "payload_json", nullable = false, columnDefinition = "TEXT")
    private String payloadJson;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private FormSubmissionStatus status;

    @Column(name = "attempt_count", nullable = false)
    @Builder.Default
    private int attemptCount = 0;

    @Column(name = "max_attempts", nullable = false)
    @Builder.Default
    private int maxAttempts = 5;

    @Column(name = "next_attempt_at", nullable = false)
    @Builder.Default
    private Instant nextAttemptAt = Instant.now();

    @Column(name = "locked_by", length = 128)
    private String lockedBy;

    @Column(name = "locked_until")
    private Instant lockedUntil;

    @Column(name = "execution_id")
    private Long executionId;

    @Column(name = "failure_reason", length = 500)
    private String failureReason;

    @Column(name = "submitted_at", nullable = false)
    private long submittedAt;

    @Column(name = "updated_at", nullable = false)
    @Builder.Default
    private Instant updatedAt = Instant.now();

    @Column(name = "dispatched_at")
    private Instant dispatchedAt;
}
