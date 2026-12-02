package com.orynx.orchestrator.webhook;

public class WebhookTriggerNotFoundException extends RuntimeException {
    public WebhookTriggerNotFoundException(String message) {
        super(message);
    }
}
