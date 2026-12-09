package com.orynx.orchestrator.chain;

public enum WorkflowChainDispatchStatus {
    PENDING,
    CLAIMED,
    RETRY_WAIT,
    DISPATCHED,
    FAILED,
    SKIPPED
}
