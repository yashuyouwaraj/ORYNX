package com.orynx.orchestrator.workflow.event.dto;

import lombok.*;

@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class ExecutionTimelineResponse {

    private Long id;
    private String eventId;
    private Long workflowId;
    private Long taskId;
    private Long executionId;
    private String taskName;
    private String status;
    private Long timestamp;
    private String eventType;
    private String eventCategory;
    private String sourceService;
    private String actorType;
    private String actorId;
    private String previousState;
    private String newState;
    private String outcome;
    private String correlationId;
    private String causationId;
    private Long generation;
    private Integer attemptNumber;
    private String errorCode;
    private String message;
    private String metadataJson;
    private String traceId;
    private String spanId;
    private Integer schemaVersion;
}
