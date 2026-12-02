package com.orynx.orchestrator.webhook.dto;

import com.orynx.orchestrator.webhook.WebhookTrigger;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class WebhookTriggerResponse {

    private Long id;
    private Long userId;
    private Long workflowId;
    private String triggerKey;
    private String name;
    private String eventType;
    private boolean enabled;
    private int replayWindowSeconds;
    private Long createdAt;
    private Long updatedAt;
    /**
     * Populated only once at creation time; always null on subsequent reads.
     */
    private String signingSecret;

    public static WebhookTriggerResponse fromEntity(WebhookTrigger entity, String oneTimeSecret) {
        return WebhookTriggerResponse.builder()
                .id(entity.getId())
                .userId(entity.getUserId())
                .workflowId(entity.getWorkflowId())
                .triggerKey(entity.getTriggerKey())
                .name(entity.getName())
                .eventType(entity.getEventType())
                .enabled(entity.isEnabled())
                .replayWindowSeconds(entity.getReplayWindowSeconds())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .signingSecret(oneTimeSecret)
                .build();
    }
}
