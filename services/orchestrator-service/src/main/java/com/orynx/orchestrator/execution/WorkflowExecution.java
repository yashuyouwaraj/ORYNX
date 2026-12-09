package com.orynx.orchestrator.execution;

import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "workflow_executions",
        indexes = {
                @Index(name = "idx_workflow_executions_wf_started", columnList = "workflow_id, started_at, id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkflowExecution {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "workflow_id")
    private Workflow workflow;

    @Enumerated(EnumType.STRING)
    private WorkflowStatus status;

    private Long startedAt;

    private Long completedAt;

    private Long durationMs;

    private Integer lastCompletedExecutionOrder;

    @Column(name = "execution_generation")
    private Long executionGeneration;

    @Column(name = "version_id")
    private Long versionId;

    @Column(name = "version_number")
    private Integer versionNumber;

    @Column(name = "input_json", columnDefinition = "TEXT")
    private String inputJson;

    @Column(name = "output_json", columnDefinition = "TEXT")
    private String outputJson;

    @Column(name = "user_id")
    private Long userId;

    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Column(name = "parent_execution_id")
    private Long parentExecutionId;

    @Column(name = "trigger_source", length = 32)
    private String triggerSource;

    @Column(name = "chain_depth", nullable = false)
    @Builder.Default
    private Integer chainDepth = 0;
}
