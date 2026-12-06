package com.orynx.orchestrator.workflow.task.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TaskExecutionEvent {
    private Long workflowId;
    private Long executionId;
    private Long taskId;
    private String taskName;
    private String status;
    private Long generation;
    private String eventId;
    private Long timestamp;
    private Long userId;

    public TaskExecutionEvent withoutUserId() {
        return TaskExecutionEvent.builder()
                .workflowId(workflowId)
                .executionId(executionId)
                .taskId(taskId)
                .taskName(taskName)
                .status(status)
                .generation(generation)
                .eventId(eventId)
                .timestamp(timestamp)
                .build();
    }
}
