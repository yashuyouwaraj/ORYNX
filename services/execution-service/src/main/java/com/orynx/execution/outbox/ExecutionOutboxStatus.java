package com.orynx.execution.outbox;

/**
 * Lifecycle statuses for execution-service transactional outbox events.
 */
public enum ExecutionOutboxStatus {
    PENDING,
    CLAIMED,
    RETRY_WAIT,
    PUBLISHED,
    DEAD_LETTERED
}
