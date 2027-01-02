package com.orynx.execution.runtime;

import java.util.function.BooleanSupplier;

public record RuntimeExecutionContext(
        Long userId,
        Long orgRefId,
        String missionId,
        Long workflowId,
        String executionId,
        String taskKey,
        String correlationId,
        BooleanSupplier cancellationCheck
) {
    public boolean isCancelled() {
        return Thread.currentThread().isInterrupted()
                || (cancellationCheck != null && cancellationCheck.getAsBoolean());
    }
}
