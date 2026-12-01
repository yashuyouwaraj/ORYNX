package com.orynx.orchestrator.schedule.dto;

import com.orynx.orchestrator.schedule.ScheduleDispatchStatus;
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
public class ScheduleExecutionResponse {
    private Long id;
    private Long scheduleId;
    private Long workflowId;
    private Long executionId;
    private Long resolvedVersionId;
    private Integer resolvedVersionNumber;
    private Long scheduledFireAt;
    private Long actualDispatchAt;
    private Long schedulerLatenessMs;
    private ScheduleDispatchStatus dispatchStatus;
    private boolean missedFireHandled;
    private String failureReason;
    private Long scheduleGeneration;
    private Long createdAt;
}
