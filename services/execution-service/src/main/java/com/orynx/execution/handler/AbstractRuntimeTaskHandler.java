package com.orynx.execution.handler;

import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.execution.observability.ExecutionMetrics;
import com.orynx.execution.runtime.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.*;

/**
 * Clean boundary between DAG TaskHandler lifecycle and ExecutionRuntime adapters.
 * Propagates tenant/workflow/execution/cancellation context, records bounded metrics,
 * and maps failure categories to retryable/non-retryable TaskHandlerResult outcomes.
 */
@RequiredArgsConstructor
public abstract class AbstractRuntimeTaskHandler implements TaskHandler {

    private final RuntimeResolver runtimeResolver;

    @Autowired(required = false)
    private ExecutionMetrics executionMetrics;

    protected abstract RuntimeType runtimeType();

    @Override
    public TaskHandlerResult execute(TaskHandlerContext context) {
        long start = System.currentTimeMillis();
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
            recordMetric(outcome.failureCategory() == RuntimeFailureCategory.HITL_REQUIRED ? "HITL_REQUIRED" : "FAILED",
                    outcome.failureCategory(), System.currentTimeMillis() - start);
            return mapPolicyOutcome(outcome.failureCategory(), outcome.reason(), context);
        }

        RuntimeExecutionResult result = outcome.runtime().execute(request);
        if (result.success()) {
            recordMetric("SUCCESS", null, result.durationMs());
            Map<String, Object> out = new LinkedHashMap<>(result.output());
            out.put("status", result.status());
            out.put("exitCode", result.exitCode());
            out.put("durationMs", result.durationMs());
            out.put("audit", result.auditMetadata());
            return TaskHandlerResult.ok(out);
        }

        if (result.failureCategory() == RuntimeFailureCategory.HITL_REQUIRED) {
            recordMetric("HITL_REQUIRED", result.failureCategory(), result.durationMs());
            return TaskHandlerResult.pauseForHumanWait(
                    WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                            .taskKey(context.getTaskKey())
                            .waitType("APPROVAL")
                            .prompt(result.errorMessage())
                            .timeoutSeconds(3600L)
                            .build()
            );
        }

        String metricOutcome = switch (result.failureCategory() != null ? result.failureCategory() : RuntimeFailureCategory.EXECUTION_ERROR) {
            case CANCELLED -> "CANCELLED";
            case TIMEOUT -> "TIMEOUT";
            default -> "FAILED";
        };
        recordMetric(metricOutcome, result.failureCategory(), result.durationMs());

        // External / side-effecting runtimes never auto-retry.
        boolean allowRetry = result.retryable() && runtimeType() == RuntimeType.PYTHON;
        if (allowRetry) {
            return TaskHandlerResult.failed(result.errorMessage());
        }
        return TaskHandlerResult.nonRetryableFailed(result.errorMessage());
    }

    private void recordMetric(String outcome, RuntimeFailureCategory category, long durationMs) {
        if (executionMetrics != null) {
            executionMetrics.recordRuntimeExecution(
                    runtimeType().name(),
                    outcome,
                    category != null ? category.name() : "NONE",
                    durationMs
            );
        }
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
