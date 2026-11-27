package com.orynx.execution.http;

public class SsrfViolationException extends RuntimeException {

    public SsrfViolationException(String message) {
        super(message);
    }
}
