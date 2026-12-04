package com.orynx.orchestrator.memory;

public class MemoryServiceUnavailableException extends RuntimeException {
    public MemoryServiceUnavailableException(String message) {
        super(message);
    }

    public MemoryServiceUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
