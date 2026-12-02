package com.orynx.orchestrator.webhook.dto;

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
public class CreateWebhookTriggerRequest {

    @NotNull(message = "workflowId is required")
    private Long workflowId;

    @NotBlank(message = "triggerKey is required")
    @Size(min = 3, max = 64, message = "triggerKey must be between 3 and 64 characters")
    private String triggerKey;

    @NotBlank(message = "name is required")
    @Size(max = 120, message = "name must not exceed 120 characters")
    private String name;

    @NotBlank(message = "eventType is required")
    @Size(min = 2, max = 64, message = "eventType must be between 2 and 64 characters")
    private String eventType;

    /**
     * Optional caller-supplied signing secret (min 16 chars). If omitted, a CSPRNG secret is generated.
     */
    private String signingSecret;

    @Min(value = 30, message = "replayWindowSeconds must be >= 30")
    @Max(value = 3600, message = "replayWindowSeconds must be <= 3600")
    private Integer replayWindowSeconds;
}
