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
public class UpdateScheduleRequest {

    @NotBlank
    private String name;

    @NotBlank
    private String cronExpression;

    @NotBlank
    private String timezone;

    @NotNull
    private ScheduleVersionPolicy versionPolicy;

    @Min(1)
    private Integer pinnedVersionNumber;

    @NotNull
    private MissedFirePolicy missedFirePolicy;

    @NotNull
    private ScheduleConcurrencyPolicy concurrencyPolicy;

    @NotNull
    @Min(0)
    private Long expectedVersion;
}
