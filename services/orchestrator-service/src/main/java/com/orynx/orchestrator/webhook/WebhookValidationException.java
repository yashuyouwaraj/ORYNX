package com.orynx.orchestrator.webhook;

public class WebhookValidationException extends RuntimeException {
    public WebhookValidationException(String message) {
        super(message);
    }
}
