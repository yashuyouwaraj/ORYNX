package com.orynx.orchestrator.workflow.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.List;

@Getter
@Setter
public class UpdateWorkflowRequest {

    @NotBlank
    private String name;

    @NotBlank
    private String goal;

    private LocalDateTime scheduledAt;

    private Long dependsOnWorkflowId;

    private Boolean autoTriggerOnDependency;

    @NotNull
    @Min(1)
    private Integer expectedVersion;

    @Valid
    @NotNull
    private List<CreateWorkflowTaskRequest> tasks;
}
