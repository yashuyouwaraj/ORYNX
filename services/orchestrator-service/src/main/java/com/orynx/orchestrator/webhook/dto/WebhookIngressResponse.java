package com.orynx.orchestrator.webhook.dto;

import com.orynx.orchestrator.webhook.WebhookDeliveryStatus;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class WebhookIngressResponse {

    private String triggerKey;
    private String deliveryId;
    private WebhookDeliveryStatus status;
    private Long executionId;
    private boolean duplicate;
}
