package com.orynx.orchestrator.webhook;

public class WebhookTriggerConflictException extends RuntimeException {
    public WebhookTriggerConflictException(String message) {
        super(message);
    }
}
