package com.orynx.orchestrator.webhook;

public enum WebhookDeliveryStatus {
    ACCEPTED,
    CLAIMED,
    DISPATCHED,
    DUPLICATE,
    FAILED,
    REJECTED
}
