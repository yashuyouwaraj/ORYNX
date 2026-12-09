package com.orynx.orchestrator.chain;

import java.time.Instant;

public record WorkflowChainDispatch(
        Long id,
        Long parentWorkflowId,
        Long parentExecutionId,
        Long childWorkflowId,
        Long userId,
        String idempotencyKey,
        Integer parentVersionNumber,
        Long parentCompletedAt,
        int chainDepth,
        WorkflowChainDispatchStatus status,
        int attemptCount,
        int maxAttempts,
        Instant nextAttemptAt,
        String lockedBy,
        Instant lockedUntil,
        Long childExecutionId,
        String lastError
) {
}
