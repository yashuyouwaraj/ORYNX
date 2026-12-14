package com.orynx.orchestrator.webhook.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WebhookTriggerTestResponse {
    private Long triggerId;
    private String triggerKey;
    private boolean triggerEnabled;
    private boolean valid;
    /**
     * "server-generated" if signature was computed by server, "client-provided" if supplied by client.
     */
    private String signatureMode;
    private Resolved resolved;
    private List<TestIssue> issues;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Resolved {
        private String eventType;
        private String deliveryId;
        private Long timestamp;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TestIssue {
        /**
         * One of: timestamp, signature, eventType, deliveryId, payload, configuration
         */
        private String stage;
        private String message;
    }
}
