package com.orynx.orchestrator.connector;

public class ConnectorConflictException extends RuntimeException {
    public ConnectorConflictException(String message) {
        super(message);
    }
}
