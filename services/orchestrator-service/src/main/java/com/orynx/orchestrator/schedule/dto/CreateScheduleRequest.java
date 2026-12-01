package com.orynx.orchestrator.schedule.dto;

import com.orynx.orchestrator.schedule.MissedFirePolicy;
import com.orynx.orchestrator.schedule.ScheduleConcurrencyPolicy;
import com.orynx.orchestrator.schedule.ScheduleVersionPolicy;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class CreateScheduleRequest {

    @NotNull
    private Long workflowId;

    @NotBlank
    @Size(max = 255)
    private String name;

    @NotBlank
    @Size(max = 128)
    private String cronExpression;

    @NotBlank
    @Size(max = 64)
    private String timezone;

    private Boolean enabled = true;

    private ScheduleVersionPolicy versionPolicy = ScheduleVersionPolicy.CURRENT_VERSION_AT_FIRE_TIME;

    @Min(1)
    private Integer pinnedVersionNumber;

    private MissedFirePolicy missedFirePolicy = MissedFirePolicy.SKIP;

    private ScheduleConcurrencyPolicy concurrencyPolicy = ScheduleConcurrencyPolicy.FORBID_OVERLAPPING;
}
