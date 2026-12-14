package com.orynx.orchestrator.webhook.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request to update an existing webhook trigger.
 * Only name, eventType, and replayWindowSeconds are mutable.
 * triggerKey, workflowId, and secret fields are immutable and must not be provided.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = false)
public class UpdateWebhookTriggerRequest {

    @Size(min = 1, max = 120, message = "name must be 1-120 characters")
    private String name;

    @Size(min = 2, max = 64, message = "eventType must be between 2 and 64 characters")
    private String eventType;

    @Min(value = 30, message = "replayWindowSeconds must be >= 30")
    @Max(value = 3600, message = "replayWindowSeconds must be <= 3600")
    private Integer replayWindowSeconds;

    // Immutable fields - must be rejected if present in request
    private String triggerKey;

    private Long workflowId;

    private String signingSecret;
}