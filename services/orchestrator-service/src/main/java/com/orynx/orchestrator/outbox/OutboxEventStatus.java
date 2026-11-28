package com.orynx.orchestrator.outbox;

/**
 * Step 33A: Strict transactional outbox event lifecycle states.
 */
public enum OutboxEventStatus {
    PENDING,
    CLAIMED,
    RETRY_WAIT,
    PUBLISHED,
    DEAD_LETTERED
}
