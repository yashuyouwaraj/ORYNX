package com.orynx.execution.handler;

import lombok.Builder;
import lombok.Getter;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

@Getter
@Builder
public class TaskHandlerContext {

    private final Long workflowId;
    private final Long userId;
    /**
     * Stable logical execution run ID (from WorkflowExecutionRequestEvent.executionId).
     * Remains constant across retries, crash recovery, and pause/resume of the same logical run,
     * and changes on explicit user-initiated workflow retry.
     */
    private final Long runExecutionId;
    private final String executionId;
    private final Long generation;
    private final String taskKey;
    private final String taskName;
    private final String taskType;
    private final int attempt;
    private final long timeoutMs;

    @Builder.Default
    private final Map<String, Object> config = Collections.emptyMap();

    @Builder.Default
    private final Map<String, Map<String, Object>> upstreamOutputs = Collections.emptyMap();

    @Builder.Default
    private final Map<String, Object> executionInput = Collections.emptyMap();

    @Builder.Default
    private final Map<String, Object> executionMemory = Collections.emptyMap();

    private final String agentKey;

    @Builder.Default
    private final Map<String, Object> agentProfile = Collections.emptyMap();

    @Builder.Default
    private final Map<String, Object> agentMemory = Collections.emptyMap();

    @Builder.Default
    private final Set<String> ancestorKeys = Collections.emptySet();

    @Builder.Default
    private final BooleanSupplier cancellationCheck = () -> false;

    public boolean isCancelled() {
        return Thread.currentThread().isInterrupted() || (cancellationCheck != null && cancellationCheck.getAsBoolean());
    }
}
