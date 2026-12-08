package com.orynx.execution.handler;

import com.orynx.execution.dag.DagExecutionProperties;
import com.orynx.execution.observability.ExecutionMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskHandlerRegistryAndMetricsHardeningTest {

    @Test
    void registryRejectsDuplicateAndBlankTaskTypesAndSupportsNormalizedLookup() {
        TaskHandler noop = stubHandler("NOOP");
        TaskHandler http = stubHandler(" http_call ");

        TaskHandlerRegistry registry = new TaskHandlerRegistry(List.of(noop, http));
        assertThat(registry.supports(null)).isTrue();
        assertThat(registry.supports("  ")).isTrue();
        assertThat(registry.supports("http_call")).isTrue();
        assertThat(registry.supports("UNKNOWN_TYPE")).isFalse();
        assertThat(registry.resolve("http_call")).isSameAs(http);
        assertThat(registry.resolve("")).isSameAs(noop);
        assertThatThrownBy(() -> registry.resolve("UNKNOWN_TYPE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported taskType");

        assertThatThrownBy(() -> new TaskHandlerRegistry(List.of(stubHandler("ECHO"), stubHandler(" echo "))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Duplicate TaskHandler registration");

        assertThatThrownBy(() -> new TaskHandlerRegistry(List.of(stubHandler("   "))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-blank taskType");
    }

    @Test
    void executionMetricsBoundsTaskTypeAndOutcomeTagCardinality() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ExecutionMetrics metrics = new ExecutionMetrics(meterRegistry);

        metrics.recordDagTaskOutcome("http_call", "completed", 25L);
        metrics.recordDagTaskOutcome("ARBITRARY_USER_INPUT_123", "WEIRD_STATUS_999", 10L);
        metrics.recordDagTaskRetryDelay("ARBITRARY_USER_INPUT_456", 100L, false);
        metrics.recordDagTaskRetryOutcome("echo", "SUCCEEDED_AFTER_RETRY");
        metrics.recordDagTaskRetryOutcome("ARBITRARY_USER_INPUT_789", "CUSTOM_RETRY_OUTCOME");

        assertThat(meterRegistry.get("orynx.dag.tasks")
                .tag("task_type", "HTTP_CALL").tag("outcome", "COMPLETED").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get("orynx.dag.tasks")
                .tag("task_type", "OTHER").tag("outcome", "OTHER").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get("orynx.dag.task.retry.delay")
                .tag("task_type", "OTHER").tag("delay_source", "BACKOFF").timer().count()).isEqualTo(1L);
        assertThat(meterRegistry.get("orynx.dag.task.retry.outcomes")
                .tag("task_type", "ECHO").tag("outcome", "SUCCEEDED_AFTER_RETRY").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get("orynx.dag.task.retry.outcomes")
                .tag("task_type", "OTHER").tag("outcome", "OTHER").counter().count()).isEqualTo(1.0);
    }

    @Test
    void transformHandlerRespectsConfiguredMaxTransformPartsAndFailsNonRetryablyOnDeterministicErrors() {
        DagExecutionProperties props = new DagExecutionProperties();
        props.setMaxTransformParts(2);
        TransformTaskHandler handler = new TransformTaskHandler(props);

        TaskHandlerResult okResult = handler.execute(TaskHandlerContext.builder()
                .taskKey("concat-ok")
                .config(Map.of("operation", "CONCAT", "delimiter", "-", "parts", List.of("a", "b")))
                .build());
        assertThat(okResult.isSuccess()).isTrue();
        assertThat(okResult.getOutput()).containsEntry("result", "a-b");

        TaskHandlerResult tooManyParts = handler.execute(TaskHandlerContext.builder()
                .taskKey("concat-too-many")
                .config(Map.of("operation", "CONCAT", "parts", List.of("a", "b", "c")))
                .build());
        assertThat(tooManyParts.isSuccess()).isFalse();
        assertThat(tooManyParts.isRetryable()).isFalse();
        assertThat(tooManyParts.getErrorMessage()).contains("2");

        TaskHandlerResult unsupportedOp = handler.execute(TaskHandlerContext.builder()
                .taskKey("bad-op")
                .config(Map.of("operation", "EVAL_SCRIPT"))
                .build());
        assertThat(unsupportedOp.isSuccess()).isFalse();
        assertThat(unsupportedOp.isRetryable()).isFalse();

        String oversized = "x".repeat(TransformTaskHandler.DEFAULT_MAX_STRING_CHARS + 1);
        TaskHandlerResult oversizedInput = handler.execute(TaskHandlerContext.builder()
                .taskKey("oversized-upper")
                .config(Map.of("operation", "UPPERCASE", "value", oversized))
                .build());
        assertThat(oversizedInput.isSuccess()).isFalse();
        assertThat(oversizedInput.isRetryable()).isFalse();
    }

    @Test
    void noopHandlerReturnsNonRetryableFailureWhenCancelled() throws Exception {
        NoopTaskHandler handler = new NoopTaskHandler();
        TaskHandlerResult cancelled = handler.execute(TaskHandlerContext.builder()
                .taskKey("noop-cancel")
                .cancellationCheck(() -> true)
                .build());
        assertThat(cancelled.isSuccess()).isFalse();
        assertThat(cancelled.isRetryable()).isFalse();
        assertThat(cancelled.getErrorMessage()).contains("cancelled");
    }

    private static TaskHandler stubHandler(String taskType) {
        return new TaskHandler() {
            @Override
            public String getTaskType() {
                return taskType;
            }

            @Override
            public TaskHandlerResult execute(TaskHandlerContext context) {
                return TaskHandlerResult.ok(java.util.Map.of());
            }
        };
    }
}
