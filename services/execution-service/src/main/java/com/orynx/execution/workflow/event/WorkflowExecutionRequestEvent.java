package com.orynx.execution.workflow.event;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import lombok.*;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkflowExecutionRequestEvent {

    private Long workflowId;

    private String workflowName;

    private List<TaskExecutionRequest> tasks;

    private String eventId;

    private Long executionId;

    private Boolean resume;

    private Long generation;

    /**
     * Explicit execution intent: INITIAL, RETRY, RECOVERY, or RESUME.
     * Avoids overloading generation > 1 to distinguish user retry from crash recovery.
     */
    private String executionMode;

    /**
     * Optional list of taskKeys already confirmed COMPLETED in orchestrator-service
     * (used during DAG-aware RESUME alongside durable execution checkpoints).
     */
    private List<String> completedTaskKeys;

    /**
     * Optional outputs of tasks completed externally in orchestrator-service (e.g., HUMAN_WAIT
     * approval/signal payloads) keyed by taskKey, used to seed checkpoints and downstream dataflow on RESUME.
     */
    private java.util.Map<String, java.util.Map<String, Object>> completedTaskOutputs;

    /**
     * Optional workflow owner userId for runtime SecretResolver scoping in execution-service.
     * Backward-compatible: legacy events without userId remain valid for non-secret tasks.
     */
    private Long userId;

    private Long versionId;

    private Integer versionNumber;

    private java.util.Map<String, Object> input;

    private java.util.Map<String, Object> memory;

    private java.util.Map<String, java.util.Map<String, Object>> agentMemories;

    private java.util.Map<String, java.util.Map<String, Object>> agents;

}