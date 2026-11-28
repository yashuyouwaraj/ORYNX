package com.orynx.orchestrator.outbox;

public class OutboxAdminForbiddenException extends RuntimeException {
    public OutboxAdminForbiddenException(String message) {
        super(message);
    }
}
