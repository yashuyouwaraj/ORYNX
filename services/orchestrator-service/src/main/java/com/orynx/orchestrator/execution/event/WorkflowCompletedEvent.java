package com.orynx.orchestrator.execution.event;

import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkflowCompletedEvent {
    private Long workflowId;
    private Long executionId;
    private String workflowName;
    private boolean success;
    private Long generation;
    private String eventId;

    public WorkflowCompletedEvent(Long workflowId, String workflowName, boolean success, Long generation, String eventId) {
        this(workflowId, null, workflowName, success, generation, eventId);
    }
}


