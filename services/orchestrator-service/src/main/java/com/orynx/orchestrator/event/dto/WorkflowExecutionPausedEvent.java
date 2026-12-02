package com.orynx.orchestrator.event.dto;

import lombok.*;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WorkflowExecutionPausedEvent {

    private Long workflowId;

    private Long executionId;

    private String workflowName;

    private Integer lastCompletedExecutionOrder;

    private Long generation;

    private String eventId;

    public WorkflowExecutionPausedEvent(Long workflowId, String workflowName, Integer lastCompletedExecutionOrder, Long generation, String eventId) {
        this(workflowId, null, workflowName, lastCompletedExecutionOrder, generation, eventId);
    }
}