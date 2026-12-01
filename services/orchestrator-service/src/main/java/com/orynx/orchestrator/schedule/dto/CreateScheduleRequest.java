package com.orynx.orchestrator.schedule.dto;

import com.orynx.orchestrator.schedule.MissedFirePolicy;
import com.orynx.orchestrator.schedule.ScheduleConcurrencyPolicy;
import com.orynx.orchestrator.schedule.ScheduleVersionPolicy;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class CreateScheduleRequest {

    @NotNull
    private Long workflowId;

    @NotBlank
    private String name;

    @NotBlank
    private String cronExpression;

    @NotBlank
    private String timezone;

    private Boolean enabled = true;

    private ScheduleVersionPolicy versionPolicy = ScheduleVersionPolicy.CURRENT_VERSION_AT_FIRE_TIME;

    @Min(1)
    private Integer pinnedVersionNumber;

    private MissedFirePolicy missedFirePolicy = MissedFirePolicy.SKIP;

    private ScheduleConcurrencyPolicy concurrencyPolicy = ScheduleConcurrencyPolicy.FORBID_OVERLAPPING;
}
