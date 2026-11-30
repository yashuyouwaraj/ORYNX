package com.orynx.orchestrator.common.observability.dto;

import com.orynx.orchestrator.workflow.event.dto.ExecutionTimelineResponse;
import lombok.Builder;
import lombok.Getter;

import java.util.List;

@Getter
@Builder
public class TraceCorrelationResponse {
    private final String traceId;
    private final List<Long> workflowIds;
    private final List<Long> executionIds;
    private final List<Long> taskIds;
    private final List<String> servicesInvolved;
    private final int eventCount;
    private final boolean truncated;
    private final int errorCount;
    private final Long startTimestamp;
    private final Long endTimestamp;
    private final Long durationMs;
    private final List<ExecutionTimelineResponse> correlatedEvents;
}
