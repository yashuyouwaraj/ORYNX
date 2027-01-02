package com.orynx.execution.handler;

import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.execution.runtime.*;
import lombok.RequiredArgsConstructor;

import java.util.*;

/**
 * Clean boundary between DAG TaskHandler lifecycle and ExecutionRuntime adapters.
 * Propagates tenant/workflow/execution/cancellation context and maps failure categories
 * to retryable/non-retryable TaskHandlerResult outcomes.
 */
@RequiredArgsConstructor
public abstract class AbstractRuntimeTaskHandler implements TaskHandler {

    private final RuntimeResolver runtimeResolver;

    protected abstract RuntimeType runtimeType();

    @Override
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (context.getConfig() != null) {
            payload.putAll(context.getConfig());
        }
        payload.putIfAbsent("input", context.getExecutionInput() != null ? context.getExecutionInput() : Map.of());
        String action = String.valueOf(payload.getOrDefault("action", "execute"));

        RuntimeExecutionContext rtCtx = new RuntimeExecutionContext(
                context.getUserId(),
                extractLong(context.getExecutionInput(), "orgRefId"),
                extractString(context.getExecutionInput(), "missionId"),
                context.getWorkflowId(),
                context.getExecutionId(),
                context.getTaskKey(),
                extractString(context.getExecutionInput(), "correlationId"),
                context::isCancelled
        );

        RuntimeExecutionPolicy overridePolicy = context.getTimeoutMs() > 0
                ? new RuntimeExecutionPolicy(
                        context.getTimeoutMs(), 0, 0, 0, 0, false,
                        Set.of(), Set.of(), Set.of(), true, 0L)
                : null;

        RuntimeExecutionRequest request = new RuntimeExecutionRequest(
                runtimeType(), action, payload, overridePolicy, rtCtx
        );

        RuntimeResolver.ResolutionOutcome outcome = runtimeResolver.resolveForRequest(request);
        if (!outcome.resolved()) {
            return mapPolicyOutcome(outcome.failureCategory(), outcome.reason(), context);
        }

        RuntimeExecutionResult result = outcome.runtime().execute(request);
        if (result.success()) {
            Map<String, Object> out = new LinkedHashMap<>(result.output());
            out.put("status", result.status());
            out.put("exitCode", result.exitCode());
            out.put("durationMs", result.durationMs());
            out.put("audit", result.auditMetadata());
            return TaskHandlerResult.ok(out);
        }

        if (result.failureCategory() == RuntimeFailureCategory.HITL_REQUIRED) {
            return TaskHandlerResult.pauseForHumanWait(
                    WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                            .taskKey(context.getTaskKey())
                            .waitType("APPROVAL")
                            .prompt(result.errorMessage())
                            .timeoutSeconds(3600L)
                            .build()
            );
        }

        if (result.retryable()) {
            return TaskHandlerResult.failed(result.errorMessage());
        }
        return TaskHandlerResult.nonRetryableFailed(result.errorMessage());
    }

    protected TaskHandlerResult mapPolicyOutcome(
            RuntimeFailureCategory category, String reason, TaskHandlerContext context
    ) {
        if (category == RuntimeFailureCategory.HITL_REQUIRED) {
            return TaskHandlerResult.pauseForHumanWait(
                    WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                            .taskKey(context.getTaskKey())
                            .waitType("APPROVAL")
                            .prompt(reason)
                            .timeoutSeconds(3600L)
                            .build()
            );
        }
        return TaskHandlerResult.nonRetryableFailed(reason);
    }

    private static Long extractLong(Map<String, Object> map, String key) {
        if (map == null || !map.containsKey(key)) {
            return null;
        }
        Object v = map.get(key);
        if (v instanceof Number n) return n.longValue();
        try {
            return v != null ? Long.parseLong(v.toString()) : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String extractString(Map<String, Object> map, String key) {
        if (map == null || !map.containsKey(key) || map.get(key) == null) {
            return null;
        }
        return map.get(key).toString();
    }
}
