package com.orynx.execution.coordination;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(
        name = "workflow_execution_coordination",
        indexes = {
                @Index(name = "idx_exec_coord_status_lease", columnList = "status, lease_expires_at"),
                @Index(name = "idx_exec_coord_wf_id", columnList = "workflow_id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkflowExecutionCoordination {

    @Id
    @Column(name = "execution_id", nullable = false)
    private Long executionId;

    @Column(name = "workflow_id", nullable = false)
    private Long workflowId;

    @Column(name = "workflow_name")
    private String workflowName;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private ExecutionCoordinationStatus status;

    @Column(name = "instance_id", length = 128)
    private String instanceId;

    @Column(name = "last_completed_execution_order")
    private Integer lastCompletedExecutionOrder;

    @Column(name = "acquired_at", nullable = false)
    private Instant acquiredAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "generation", nullable = false)
    @Builder.Default
    private Long generation = 1L;

    @Column(name = "recovery_attempts", nullable = false)
    @Builder.Default
    private Integer recoveryAttempts = 0;

    @Column(name = "payload_json", columnDefinition = "TEXT")
    private String payloadJson;

    @Column(name = "input_json", columnDefinition = "TEXT")
    private String inputJson;

    @Column(name = "outbox_sequence", nullable = false, insertable = false, updatable = false)
    @Builder.Default
    private Long outboxSequence = 0L;

    @Column(name = "version_id")
    private Long versionId;

    @Column(name = "version_number")
    private Integer versionNumber;

    @Version
    @Column(name = "version")
    private Long version;

    public static class WorkflowExecutionCoordinationBuilder {
        public WorkflowExecutionCoordination build() {
            if (this.executionId == null) {
                this.executionId = this.workflowId;
            }
            return new WorkflowExecutionCoordination(
                    this.executionId,
                    this.workflowId,
                    this.workflowName,
                    this.status,
                    this.instanceId,
                    this.lastCompletedExecutionOrder,
                    this.acquiredAt,
                    this.updatedAt,
                    this.leaseExpiresAt,
                    this.generation$set ? this.generation$value : 1L,
                    this.recoveryAttempts$set ? this.recoveryAttempts$value : 0,
                    this.payloadJson,
                    this.inputJson,
                    this.outboxSequence$set ? this.outboxSequence$value : 0L,
                    this.versionId,
                    this.versionNumber,
                    this.version
            );
        }
    }
}
