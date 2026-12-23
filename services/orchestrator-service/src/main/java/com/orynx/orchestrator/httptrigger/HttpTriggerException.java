package com.orynx.orchestrator.httptrigger;

import org.springframework.http.HttpStatus;

public class HttpTriggerException extends RuntimeException {
    private final HttpStatus status;

    public HttpTriggerException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
