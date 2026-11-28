package com.orynx.orchestrator.event.dto;

import lombok.*;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WorkflowPausedEvent {

    private Long workflowId;

    private String workflowName;

    private String eventId;

    private Long generation;
}