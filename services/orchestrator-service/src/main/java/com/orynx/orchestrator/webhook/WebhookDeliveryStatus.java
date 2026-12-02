package com.orynx.orchestrator.webhook;

public enum WebhookDeliveryStatus {
    ACCEPTED,
    DISPATCHED,
    DUPLICATE,
    FAILED,
    REJECTED
}
