package com.orynx.orchestrator.event.dto;

import lombok.*;

import java.util.List;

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

    /**
     * Optional declarative human wait specs requested by HUMAN_WAIT DAG nodes.
     */
    private List<HumanWaitSpec> humanWaits;

    public WorkflowExecutionPausedEvent(Long workflowId, String workflowName, Integer lastCompletedExecutionOrder, Long generation, String eventId) {
        this(workflowId, null, workflowName, lastCompletedExecutionOrder, generation, eventId, null);
    }

    public WorkflowExecutionPausedEvent(Long workflowId, Long executionId, String workflowName, Integer lastCompletedExecutionOrder, Long generation, String eventId) {
        this(workflowId, executionId, workflowName, lastCompletedExecutionOrder, generation, eventId, null);
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class HumanWaitSpec {
        private String taskKey;
        private String waitType;
        private String prompt;
        private String expectedSignalName;
        private Long timeoutSeconds;
    }
}