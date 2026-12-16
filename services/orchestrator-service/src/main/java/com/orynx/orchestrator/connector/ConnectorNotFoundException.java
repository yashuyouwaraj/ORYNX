package com.orynx.orchestrator.connector;

public class ConnectorNotFoundException extends RuntimeException {
    public ConnectorNotFoundException(String message) {
        super(message);
    }
}
