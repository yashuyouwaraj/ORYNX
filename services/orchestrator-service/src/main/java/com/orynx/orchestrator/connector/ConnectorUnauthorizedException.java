package com.orynx.orchestrator.connector;

public class ConnectorUnauthorizedException extends RuntimeException {
    public ConnectorUnauthorizedException(String message) {
        super(message);
    }
}
