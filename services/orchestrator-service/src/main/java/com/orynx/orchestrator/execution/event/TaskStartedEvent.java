package com.orynx.orchestrator.execution.event;

import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class TaskStartedEvent {
    private Long workflowId;
    private Long executionId;
    private String workflowName;
    private String taskKey;
    private String taskName;
    private String taskType;
    private Integer executionOrder;
    private Long generation;
    private String eventId;
    private String agentKey;
}
