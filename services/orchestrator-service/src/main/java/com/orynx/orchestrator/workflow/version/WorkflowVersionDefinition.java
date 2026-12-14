package com.orynx.orchestrator.workflow.version;

import com.orynx.orchestrator.workflow.event.dto.TaskExecutionRequest;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

/**
 * Canonical, immutable workflow definition persisted inside {@link WorkflowVersion#getDefinitionJson()}.
 * Preserves all execution-relevant fields without storing decrypted secrets.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkflowVersionDefinition {
    private String name;
    private String goal;
    private String scheduledAt;
    private Long dependsOnWorkflowId;
    private Boolean autoTriggerOnDependency;
    private List<TaskExecutionRequest> tasks;
}
