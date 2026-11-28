package com.orynx.orchestrator.outbox;

public class OutboxEventNotReplayableException extends RuntimeException {
    public OutboxEventNotReplayableException(String message) {
        super(message);
    }
}
