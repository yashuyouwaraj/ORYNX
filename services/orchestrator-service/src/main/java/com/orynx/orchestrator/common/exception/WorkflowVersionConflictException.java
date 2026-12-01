package com.orynx.orchestrator.common.exception;

public class WorkflowVersionConflictException extends RuntimeException {
    public WorkflowVersionConflictException(String message) {
        super(message);
    }
}
