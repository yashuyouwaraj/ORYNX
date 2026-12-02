package com.orynx.orchestrator.event.dto;

import lombok.*;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WorkflowResumedEvent {
    private Long workflowId;
    private Long executionId;
    private String workflowName;
    private String eventId;
    private Long generation;

    public WorkflowResumedEvent(Long workflowId, String workflowName, String eventId, Long generation) {
        this(workflowId, null, workflowName, eventId, generation);
    }
}


