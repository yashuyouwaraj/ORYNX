package com.orynx.execution.outbox;

/**
 * Step 33B (S33B-H-01): Fail-closed exception thrown when execution-service outbox writes
 * are disabled (operational drain mode: orynx.execution.outbox.write-enabled=false).
 *
 * <p>Prevents silent fallback to direct asynchronous Kafka publishing, ensuring neither
 * state/event dual-write loss nor per-workflow outbox barrier bypass can occur.
 */
public class ExecutionOutboxDisabledException extends IllegalStateException {

    public ExecutionOutboxDisabledException(String message) {
        super(message);
    }
}
