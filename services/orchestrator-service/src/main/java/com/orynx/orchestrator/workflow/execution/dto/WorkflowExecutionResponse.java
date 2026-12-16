package com.orynx.orchestrator.workflow.execution.dto;

import com.orynx.orchestrator.workflow.WorkflowStatus;
import lombok.*;

@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class WorkflowExecutionResponse {
    private Long id;
    private Long workflowId;
    private WorkflowStatus status;
    private Long startedAt;
    private Long completedAt;
    private Long durationMs;
    private Long executionGeneration;
    private Long versionId;
    private Integer versionNumber;
    private String inputJson;
    private String outputJson;
    private Long parentExecutionId;
    private Long parentWorkflowId;
    private String triggerSource;
    private Integer chainDepth;
    private String idempotencyKey;
}
