package com.orynx.orchestrator.webhook.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WebhookTriggerTestRequest {
    /**
     * Raw webhook body as a JSON string (exact bytes used for HMAC). Required.
     */
    private String payload;

    /**
     * Epoch seconds as string. Optional; defaults to now.
     */
    private String timestamp;

    /**
     * Optional delivery id for validation. Defaults to test-&lt;uuid8&gt;.
     */
    private String deliveryId;

    /**
     * Optional event type. Defaults to trigger.eventType.
     */
    private String eventType;

    /**
     * Optional signature header value (sha256=...). If absent, server generates and verifies.
     */
    private String signature;
}
