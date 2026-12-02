package com.orynx.orchestrator.webhook;

public class WebhookUnauthorizedException extends RuntimeException {
    public WebhookUnauthorizedException(String message) {
        super(message);
    }
}
