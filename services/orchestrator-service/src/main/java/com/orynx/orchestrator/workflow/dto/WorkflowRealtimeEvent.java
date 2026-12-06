package com.orynx.orchestrator.workflow.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class WorkflowRealtimeEvent {
    private Long workflowId;
    private Long executionId;
    private String workflowName;
    private String goal;
    private String status;
    private Long generation;
    private Long timestamp;
    private String eventId;
    private Long userId;

    public WorkflowRealtimeEvent withoutUserId() {
        return WorkflowRealtimeEvent.builder()
                .workflowId(workflowId)
                .executionId(executionId)
                .workflowName(workflowName)
                .goal(goal)
                .status(status)
                .generation(generation)
                .timestamp(timestamp)
                .eventId(eventId)
                .build();
    }
}
