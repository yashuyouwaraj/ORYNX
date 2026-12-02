package com.orynx.orchestrator.event.dto;

import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkflowCancelledEvent {
    private Long workflowId;
    private Long executionId;
    private String workflowName;
    private String eventId;
    private Long generation;

    public WorkflowCancelledEvent(Long workflowId, String workflowName, String eventId, Long generation) {
        this(workflowId, null, workflowName, eventId, generation);
    }
}
