package com.orynx.execution.event.dto;

import lombok.*;

@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class WorkflowCompletedEvent {
    private Long workflowId;
    private Long executionId;
    private String workflowName;
    private boolean success;
    private Long generation;
    private String eventId;
}
