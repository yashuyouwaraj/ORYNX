package com.orynx.orchestrator.schedule.dto;

import com.orynx.orchestrator.schedule.MissedFirePolicy;
import com.orynx.orchestrator.schedule.ScheduleConcurrencyPolicy;
import com.orynx.orchestrator.schedule.ScheduleType;
import com.orynx.orchestrator.schedule.ScheduleVersionPolicy;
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
public class ScheduleResponse {
    private Long id;
    private Long workflowId;
    private String workflowName;
    private String name;
    private ScheduleType scheduleType;
    private String cronExpression;
    private String timezone;
    private boolean enabled;
    private boolean paused;
    private Long nextFireAt;
    private Long lastFireAt;
    private ScheduleVersionPolicy versionPolicy;
    private Integer pinnedVersionNumber;
    private MissedFirePolicy missedFirePolicy;
    private ScheduleConcurrencyPolicy concurrencyPolicy;
    private Long scheduleGeneration;
    private Long version;
    private Long createdAt;
    private Long updatedAt;
}
