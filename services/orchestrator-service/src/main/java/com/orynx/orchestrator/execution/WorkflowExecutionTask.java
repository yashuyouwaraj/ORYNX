package com.orynx.orchestrator.execution;

import com.orynx.orchestrator.workflow.task.TaskStatus;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "workflow_execution_tasks",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_wf_exec_tasks_exec_key", columnNames = {"execution_id", "task_key"})
        },
        indexes = {
                @Index(name = "idx_wf_exec_tasks_exec_id", columnList = "execution_id, execution_order, id"),
                @Index(name = "idx_wf_exec_tasks_wf_id", columnList = "workflow_id, execution_id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkflowExecutionTask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "execution_id", nullable = false)
    private Long executionId;

    @Column(name = "workflow_id", nullable = false)
    private Long workflowId;

    @Column(name = "task_key", nullable = false, length = 64)
    private String taskKey;

    @Column(name = "name")
    private String name;

    @Column(name = "task_type", length = 32)
    @Builder.Default
    private String taskType = "NOOP";

    @Column(name = "agent_key", length = 64)
    private String agentKey;

    @Column(name = "priority", nullable = false, length = 16)
    @Builder.Default
    private String priority = "NORMAL";

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private TaskStatus status;

    @Column(name = "execution_order")
    private Integer executionOrder;

    @Column(name = "depends_on_json", columnDefinition = "TEXT")
    private String dependsOnJson;

    @Column(name = "config_json", columnDefinition = "TEXT")
    private String configJson;

    @Column(name = "when_json", columnDefinition = "TEXT")
    private String whenJson;

    @Column(name = "join_policy", length = 32)
    private String joinPolicy;

    @Column(name = "retry_policy_json", columnDefinition = "TEXT")
    private String retryPolicyJson;

    @Column(name = "timeout_ms")
    @Builder.Default
    private Long timeoutMs = 30_000L;

    @Column(name = "output_json", columnDefinition = "TEXT")
    private String outputJson;

    @Column(name = "error_message", length = 512)
    private String errorMessage;

    @Column(name = "started_at")
    private Long startedAt;

    @Column(name = "completed_at")
    private Long completedAt;

    @Column(name = "retry_count")
    @Builder.Default
    private Integer retryCount = 0;

    @Column(name = "max_retries")
    @Builder.Default
    private Integer maxRetries = 3;

    @PrePersist
    @PostLoad
    void initDefaults() {
        if (priority == null || priority.isBlank()) {
            priority = "NORMAL";
        }
    }
}
