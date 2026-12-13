package com.orynx.orchestrator.webhook.dto;

import com.orynx.orchestrator.webhook.WebhookDelivery;
import com.orynx.orchestrator.webhook.WebhookDeliveryStatus;
import lombok.Builder;
import lombok.Data;

import java.time.Instant;

@Data
@Builder
public class WebhookDeliveryResponse {

    private Long id;
    private Long triggerId;
    private String deliveryId;
    private String eventType;
    private Long requestTimestamp;
    private WebhookDeliveryStatus status;
    private Long executionId;
    private String failureReason;
    private Long receivedAt;

    // Added in V18 for durability observability
    private int attemptCount;
    private int maxAttempts;
    private Instant nextAttemptAt;
    private Instant dispatchedAt;

    public static WebhookDeliveryResponse fromEntity(WebhookDelivery entity) {
        return WebhookDeliveryResponse.builder()
                .id(entity.getId())
                .triggerId(entity.getTriggerId())
                .deliveryId(entity.getDeliveryId())
                .eventType(entity.getEventType())
                .requestTimestamp(entity.getRequestTimestamp())
                .status(entity.getStatus())
                .executionId(entity.getExecutionId())
                .failureReason(entity.getFailureReason())
                .receivedAt(entity.getReceivedAt())
                .attemptCount(entity.getAttemptCount())
                .maxAttempts(entity.getMaxAttempts())
                .nextAttemptAt(entity.getNextAttemptAt())
                .dispatchedAt(entity.getDispatchedAt())
                .build();
    }
}
