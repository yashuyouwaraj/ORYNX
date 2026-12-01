package com.orynx.orchestrator.workflow.dto;

import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class StartWorkflowExecutionRequest {
    @Min(1)
    private Integer versionNumber;
}
