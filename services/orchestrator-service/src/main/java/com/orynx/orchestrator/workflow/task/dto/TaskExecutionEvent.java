package com.orynx.orchestrator.workflow.task.dto;

import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class TaskExecutionEvent {
    private Long workflowId;
    private Long executionId;
    private Long taskId;
    private String taskName;
    private String status;
    private Long generation;
    private String eventId;
    private Long timestamp;
}
