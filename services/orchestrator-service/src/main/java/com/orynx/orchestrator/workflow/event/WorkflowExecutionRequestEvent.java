package com.orynx.orchestrator.workflow.event;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.orynx.orchestrator.workflow.event.dto.TaskExecutionRequest;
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

    /**
     * Optional bounded runtime input payload for {{input.<path>}} dataflow resolution.
     */
    private java.util.Map<String, Object> input;

    /**
     * Optional bounded read-only organizational/workflow/execution memory snapshot for {{memory.<path>}} resolution.
     */
    private java.util.Map<String, Object> memory;

    /**
     * Step 72: Optional bounded per-agent memory snapshots keyed by agentKey (AGENT scope),
     * overlaid on top of workflow/org memory only for tasks assigned to that agentKey.
     */
    private java.util.Map<String, java.util.Map<String, Object>> agentMemories;

    /**
     * Slice 3A: Optional bounded tenant-scoped agent profile metadata keyed by agentKey
     * for {{agent.*}} template resolution (only safe fields: agentKey, displayName, role, metadata).
     */
    private java.util.Map<String, java.util.Map<String, Object>> agents;

}