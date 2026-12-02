package com.orynx.orchestrator.hitl.dto;

import com.orynx.orchestrator.hitl.HumanWaitType;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CreateHumanWaitRequest {

    @NotNull(message = "workflowId is required")
    private Long workflowId;

    @NotNull(message = "executionId is required")
    private Long executionId;

    @Size(max = 64, message = "taskKey must not exceed 64 characters")
    private String taskKey;

    @NotNull(message = "waitType is required")
    private HumanWaitType waitType;

    @NotBlank(message = "prompt is required")
    @Size(max = 1000, message = "prompt must not exceed 1000 characters")
    private String prompt;

    @Size(max = 64, message = "expectedSignalName must not exceed 64 characters")
    private String expectedSignalName;

    /**
     * Optional timeout in seconds from creation (minimum 10 seconds, maximum 30 days).
     */
    @Min(value = 10, message = "timeoutSeconds must be >= 10")
    @Max(value = 2592000, message = "timeoutSeconds must not exceed 2592000 (30 days)")
    private Long timeoutSeconds;
}
