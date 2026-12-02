package com.orynx.execution.event.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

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