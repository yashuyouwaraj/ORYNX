package com.orynx.execution.dag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import com.orynx.execution.handler.TaskHandler;
import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerRegistry;
import com.orynx.execution.handler.TaskHandlerResult;
import com.orynx.execution.http.HttpCallTaskHandler;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.observability.ExecutionMetrics;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Step 31: Unit, concurrency, Retry-After, cooperative abort, and observability tests
 * for the resilient task retry backoff engine.
 */
class Step31RetryResilienceTest {

    private ThreadPoolTaskExecutor executor;
    private DagExecutionProperties properties;
    private TaskCheckpointService checkpointService;
    private ExecutionEventProducer eventProducer;
    private WorkflowCancellationRegistry cancellationRegistry;
    private WorkflowPauseRegistry pauseRegistry;
    private ExecutionCoordinationService coordinationService;
    private ActiveExecutionTracker activeExecutionTracker;
    private SimpleMeterRegistry meterRegistry;
    private ExecutionMetrics executionMetrics;

    @BeforeEach
    void setUp() {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("step31-dag-test-");
        executor.initialize();

        properties = new DagExecutionProperties();
        properties.setMaxPerWorkflowConcurrency(4);
        properties.setDefaultInitialBackoffMs(20L);
        properties.setDefaultMaxBackoffMs(500L);
        properties.setDefaultBackoffMultiplier(2.0);
        properties.setDefaultJitterEnabled(false);

        checkpointService = mock(TaskCheckpointService.class);
        when(checkpointService.loadCheckpointsByTaskKey(anyLong())).thenReturn(Map.of());
        when(checkpointService.markTaskRunning(anyLong(), anyString(), any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(true);

        eventProducer = mock(ExecutionEventProducer.class);
        cancellationRegistry = new WorkflowCancellationRegistry();
        pauseRegistry = new WorkflowPauseRegistry();
        coordinationService = mock(ExecutionCoordinationService.class);
        activeExecutionTracker = new ActiveExecutionTracker();
        meterRegistry = new SimpleMeterRegistry();
        executionMetrics = new ExecutionMetrics(meterRegistry);
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
    }

    // -------------------------------------------------------------------------
    // 1. RetryBackoffCalculator unit tests (growth, jitter, cap, overflow, Retry-After)
    // -------------------------------------------------------------------------

    @Test
    void calculatorEnforcesExponentialGrowthFullJitterCapAndOverflowSafety() {
        RetryBackoffCalculator.RetryPolicy noJitter = new RetryBackoffCalculator.RetryPolicy(100L, 500L, 2.0, false);
        assertThat(RetryBackoffCalculator.computeDelayMs(noJitter, 1, null)).isEqualTo(100L);
        assertThat(RetryBackoffCalculator.computeDelayMs(noJitter, 2, null)).isEqualTo(200L);
        assertThat(RetryBackoffCalculator.computeDelayMs(noJitter, 3, null)).isEqualTo(400L);
        assertThat(RetryBackoffCalculator.computeDelayMs(noJitter, 4, null)).isEqualTo(500L); // capped

        // Overflow safety on huge attempt number & multiplier
        RetryBackoffCalculator.RetryPolicy huge = new RetryBackoffCalculator.RetryPolicy(1000L, 60_000L, 10.0, false);
        assertThat(RetryBackoffCalculator.computeDelayMs(huge, 1000, null)).isEqualTo(60_000L);

        // Full jitter stays strictly within [0, expCap]
        RetryBackoffCalculator.RetryPolicy jittered = new RetryBackoffCalculator.RetryPolicy(200L, 1000L, 2.0, true);
        assertThat(RetryBackoffCalculator.computeDelayMs(jittered, 1, null, bound -> 0L)).isEqualTo(0L);
        assertThat(RetryBackoffCalculator.computeDelayMs(jittered, 1, null, bound -> bound)).isEqualTo(200L);
        for (int i = 0; i < 50; i++) {
            long sample = RetryBackoffCalculator.computeDelayMs(jittered, 2, null);
            assertThat(sample).isBetween(0L, 400L);
        }

        // Retry-After integration: max(computed, min(retryAfterMs, maxBackoffMs)) + accurate attribution
        RetryBackoffCalculator.ComputedBackoff hintWins = RetryBackoffCalculator.computeBackoff(noJitter, 1, 350L);
        assertThat(hintWins.delayMs()).isEqualTo(350L);
        assertThat(hintWins.retryAfterApplied()).isTrue();

        RetryBackoffCalculator.ComputedBackoff backoffWins = RetryBackoffCalculator.computeBackoff(noJitter, 2, 50L);
        assertThat(backoffWins.delayMs()).isEqualTo(200L);
        assertThat(backoffWins.retryAfterApplied()).isFalse();

        RetryBackoffCalculator.ComputedBackoff hintCapped = RetryBackoffCalculator.computeBackoff(noJitter, 1, 999_999L);
        assertThat(hintCapped.delayMs()).isEqualTo(500L);
        assertThat(hintCapped.retryAfterApplied()).isTrue();
    }

    // -------------------------------------------------------------------------
    // 2. Bounded HTTP Retry-After header parsing (delta-seconds + RFC 1123 HTTP-date)
    // -------------------------------------------------------------------------

    @Test
    void parsesBoundedRetryAfterDeltaSecondsHttpDateAndRejectsMalformedValues() {
        Instant now = Instant.parse("2026-11-27T12:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        long maxBackoff = 30_000L;

        // Delta-seconds
        assertThat(HttpCallTaskHandler.parseBoundedRetryAfterMs("3", fixedClock, maxBackoff)).isEqualTo(3_000L);
        assertThat(HttpCallTaskHandler.parseBoundedRetryAfterMs("0", fixedClock, maxBackoff)).isEqualTo(0L);
        assertThat(HttpCallTaskHandler.parseBoundedRetryAfterMs("99999999999999999999", fixedClock, maxBackoff))
                .isEqualTo(maxBackoff);

        // RFC 1123 HTTP-date (future & expired)
        String futureDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(now.plusSeconds(12).atOffset(ZoneOffset.UTC));
        assertThat(HttpCallTaskHandler.parseBoundedRetryAfterMs(futureDate, fixedClock, maxBackoff)).isEqualTo(12_000L);

        String farFutureDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(now.plusSeconds(600).atOffset(ZoneOffset.UTC));
        assertThat(HttpCallTaskHandler.parseBoundedRetryAfterMs(farFutureDate, fixedClock, maxBackoff)).isEqualTo(maxBackoff);

        String pastDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(now.minusSeconds(10).atOffset(ZoneOffset.UTC));
        assertThat(HttpCallTaskHandler.parseBoundedRetryAfterMs(pastDate, fixedClock, maxBackoff)).isEqualTo(0L);

        // Negative, blank, null, malformed -> null (fallback to computed backoff)
        assertThat(HttpCallTaskHandler.parseBoundedRetryAfterMs("-5", fixedClock, maxBackoff)).isNull();
        assertThat(HttpCallTaskHandler.parseBoundedRetryAfterMs("not-a-date", fixedClock, maxBackoff)).isNull();
        assertThat(HttpCallTaskHandler.parseBoundedRetryAfterMs("   ", fixedClock, maxBackoff)).isNull();
        assertThat(HttpCallTaskHandler.parseBoundedRetryAfterMs(null, fixedClock, maxBackoff)).isNull();
    }

    // -------------------------------------------------------------------------
    // 3. Coordinator retry backoff, Retry-After respect, permanent failure, metrics
    // -------------------------------------------------------------------------

    @Test
    void retriesTransientFailureWithRetryAfterAndRecordsMetrics() {
        AtomicInteger attempts = new AtomicInteger(0);
        TaskHandler flakyHandler = new StubHandler("HTTP_CALL", ctx -> {
            int n = attempts.incrementAndGet();
            if (n == 1) {
                return TaskHandlerResult.failed("HTTP_CALL failed with HTTP 429", 60L);
            }
            return TaskHandlerResult.ok(Map.of("statusCode", 200));
        });

        DagExecutionCoordinator coordinator = buildCoordinator(flakyHandler);
        WorkflowExecutionRequestEvent event = singleTaskEvent(1001L, "HTTP_CALL", 2, Map.of(
                "initialBackoffMs", 10L,
                "maxBackoffMs", 200L,
                "backoffMultiplier", 2.0,
                "jitter", false
        ));

        long start = System.currentTimeMillis();
        coordinator.executeDag(event, 1L, "worker-1");
        long elapsed = System.currentTimeMillis() - start;

        assertThat(attempts.get()).isEqualTo(2);
        assertThat(elapsed).isGreaterThanOrEqualTo(50L);
        verify(checkpointService).markTaskTerminal(
                eq(1001L), eq("t1"), any(), any(), any(), any(),
                eq(TaskCheckpointStatus.COMPLETED), eq(1L), any(), eq(2), any(), isNull()
        );

        assertThat(meterRegistry.get("orynx.dag.task.retry.delay")
                .tag("task_type", "HTTP_CALL")
                .tag("delay_source", "RETRY_AFTER")
                .timer().count()).isEqualTo(1L);
        assertThat(meterRegistry.get("orynx.dag.task.retry.outcomes")
                .tag("task_type", "HTTP_CALL")
                .tag("outcome", "SUCCEEDED_AFTER_RETRY")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    void permanentFailureFailsImmediatelyWithoutBackoff() {
        AtomicInteger attempts = new AtomicInteger(0);
        TaskHandler permanentFail = new StubHandler("HTTP_CALL", ctx -> {
            attempts.incrementAndGet();
            return TaskHandlerResult.nonRetryableFailed("HTTP_CALL failed with permanent HTTP 400");
        });

        DagExecutionCoordinator coordinator = buildCoordinator(permanentFail);
        WorkflowExecutionRequestEvent event = singleTaskEvent(1002L, "HTTP_CALL", 3, Map.of(
                "initialBackoffMs", 5_000L,
                "maxBackoffMs", 10_000L,
                "jitter", false
        ));

        long start = System.currentTimeMillis();
        coordinator.executeDag(event, 1L, "worker-1");
        long elapsed = System.currentTimeMillis() - start;

        assertThat(attempts.get()).isEqualTo(1);
        assertThat(elapsed).isLessThan(1_000L);
        verify(checkpointService).markTaskTerminal(
                eq(1002L), eq("t1"), any(), any(), any(), any(),
                eq(TaskCheckpointStatus.FAILED), eq(1L), any(), eq(1), isNull(), contains("400")
        );
    }

    @Test
    void zeroRetriesFailsImmediatelyWithoutBackoff() {
        AtomicInteger attempts = new AtomicInteger(0);
        TaskHandler failing = new StubHandler("SIMULATED", ctx -> {
            attempts.incrementAndGet();
            return TaskHandlerResult.failed("Transient error");
        });

        DagExecutionCoordinator coordinator = buildCoordinator(failing);
        WorkflowExecutionRequestEvent event = singleTaskEvent(1003L, "SIMULATED", 0, Map.of(
                "initialBackoffMs", 5_000L,
                "maxBackoffMs", 10_000L,
                "jitter", false
        ));

        long start = System.currentTimeMillis();
        coordinator.executeDag(event, 1L, "worker-1");
        long elapsed = System.currentTimeMillis() - start;

        assertThat(attempts.get()).isEqualTo(1);
        assertThat(elapsed).isLessThan(1_000L);
    }

    // -------------------------------------------------------------------------
    // 4. Cooperative abort during retry backoff sleep (cancel, pause, fence, shutdown)
    // -------------------------------------------------------------------------

    @Test
    void cancellationAbortsRetryBackoffImmediatelyWithZeroExtraAttempts() throws Exception {
        assertCooperativeAbortDuringBackoff(1010L, "CANCELLED_DURING_BACKOFF",
                (wfId, fencedFlag) -> cancellationRegistry.cancel(wfId));
    }

    @Test
    void pauseAbortsRetryBackoffImmediatelyWithZeroExtraAttempts() throws Exception {
        assertCooperativeAbortDuringBackoff(1011L, "PAUSED_DURING_BACKOFF",
                (wfId, fencedFlag) -> pauseRegistry.pause(wfId));
    }

    @Test
    void fencingLossAbortsRetryBackoffImmediatelyWithZeroExtraAttempts() throws Exception {
        assertCooperativeAbortDuringBackoff(1012L, "FENCED_DURING_BACKOFF",
                (wfId, fencedFlag) -> fencedFlag.set(true));
    }

    @Test
    void executorShutdownAbortsRetryBackoffWithoutCancellingWorkflowAndAllowsRecovery() throws Exception {
        assertCooperativeAbortDuringBackoff(1013L, "SHUTDOWN_DURING_BACKOFF",
                (wfId, fencedFlag) -> executor.getThreadPoolExecutor().shutdown());

        // S31-M-01: Graceful shutdown must NOT persist CANCELLED checkpoint, publish cancellation, or markCancelled
        verify(checkpointService, never()).markTaskTerminal(
                eq(1013L), anyString(), any(), any(), any(), any(),
                eq(TaskCheckpointStatus.CANCELLED), any(), any(), anyInt(), any(), any()
        );
        verify(eventProducer, never()).publishTaskCompleted(any());
        verify(eventProducer, never()).publishWorkflowCompleted(any());
        verify(coordinationService, never()).markCancelled(eq(1013L));

        // Verify recovery on a fresh healthy worker executor completes cleanly
        ThreadPoolTaskExecutor recoveryExecutor = new ThreadPoolTaskExecutor();
        recoveryExecutor.setCorePoolSize(2);
        recoveryExecutor.setMaxPoolSize(4);
        recoveryExecutor.setQueueCapacity(16);
        recoveryExecutor.initialize();
        try {
            AtomicInteger recoveredAttempts = new AtomicInteger(0);
            TaskHandler healthyHandler = new StubHandler("SIMULATED", ctx -> {
                recoveredAttempts.incrementAndGet();
                return TaskHandlerResult.ok(Map.of("recovered", true));
            });
            DagExecutionCoordinator recoveryCoordinator = new DagExecutionCoordinator(
                    recoveryExecutor, properties, new TaskHandlerRegistry(List.of(healthyHandler)),
                    checkpointService, eventProducer, cancellationRegistry, pauseRegistry,
                    coordinationService, activeExecutionTracker, new ObjectMapper()
            );
            WorkflowExecutionRequestEvent recoveryEvent = singleTaskEvent(1013L, "SIMULATED", 2, Map.of(
                    "initialBackoffMs", 10L, "maxBackoffMs", 100L, "jitter", false
            ));
            recoveryEvent.setExecutionMode("RECOVERY");
            recoveryCoordinator.executeDag(recoveryEvent, 2L, "worker-2");
            assertThat(recoveredAttempts.get()).isEqualTo(1);
            verify(checkpointService).markTaskTerminal(
                    eq(1013L), eq("t1"), any(), any(), any(), any(),
                    eq(TaskCheckpointStatus.COMPLETED), eq(2L), eq("worker-2"), eq(1), any(), isNull()
            );
        } finally {
            recoveryExecutor.shutdown();
        }
    }

    @Test
    void unexpectedInterruptionDuringBackoffAbortsAsShutdownWithoutCancellingWorkflow() throws Exception {
        AtomicInteger attempts = new AtomicInteger(0);
        CountDownLatch workerCaptured = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Thread> workerThreadRef = new java.util.concurrent.atomic.AtomicReference<>();
        TaskHandler failingHandler = new StubHandler("SIMULATED", ctx -> {
            attempts.incrementAndGet();
            workerThreadRef.set(Thread.currentThread());
            workerCaptured.countDown();
            return TaskHandlerResult.failed("Transient upstream timeout");
        });

        DagExecutionCoordinator coordinator = buildCoordinator(failingHandler);
        WorkflowExecutionRequestEvent event = singleTaskEvent(1014L, "SIMULATED", 3, Map.of(
                "initialBackoffMs", 15_000L, "maxBackoffMs", 30_000L, "jitter", false
        ));

        Thread interrupter = new Thread(() -> {
            try {
                if (workerCaptured.await(5, TimeUnit.SECONDS)) {
                    Thread.sleep(80L);
                    Thread t = workerThreadRef.get();
                    if (t != null) {
                        t.interrupt();
                    }
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        interrupter.start();

        long start = System.currentTimeMillis();
        coordinator.executeDag(event, 1L, "worker-1");
        long elapsed = System.currentTimeMillis() - start;
        interrupter.join(2_000L);

        assertThat(attempts.get()).isEqualTo(1);
        assertThat(elapsed).isLessThan(2_000L);
        assertThat(meterRegistry.get("orynx.dag.task.retry.outcomes")
                .tag("task_type", "SIMULATED")
                .tag("outcome", "SHUTDOWN_DURING_BACKOFF")
                .counter().count()).isEqualTo(1.0);
        verify(checkpointService, never()).markTaskTerminal(
                eq(1014L), anyString(), any(), any(), any(), any(),
                eq(TaskCheckpointStatus.CANCELLED), any(), any(), anyInt(), any(), any()
        );
        verify(eventProducer, never()).publishTaskCompleted(any());
        verify(coordinationService, never()).markCancelled(eq(1014L));
    }

    @Test
    void s31m01_retryDelayMetricSkippedWhenAlreadyPausedAndAttributesBackoffWhenLargerThanRetryAfter() {
        // 1. Retry-After (15ms) < computed backoff (60ms) -> delay_source must be BACKOFF
        AtomicInteger attempts = new AtomicInteger(0);
        TaskHandler handler = new StubHandler("HTTP_CALL", ctx -> {
            if (attempts.incrementAndGet() == 1) {
                return TaskHandlerResult.failed("HTTP 503", 15L);
            }
            return TaskHandlerResult.ok(Map.of("ok", true));
        });
        DagExecutionCoordinator coordinator = buildCoordinator(handler);
        coordinator.executeDag(singleTaskEvent(1020L, "HTTP_CALL", 2, Map.of(
                "initialBackoffMs", 60L, "maxBackoffMs", 200L, "jitter", false
        )), 1L, "worker-1");

        assertThat(meterRegistry.get("orynx.dag.task.retry.delay")
                .tag("task_type", "HTTP_CALL")
                .tag("delay_source", "BACKOFF")
                .timer().count()).isEqualTo(1L);
        assertThat(meterRegistry.find("orynx.dag.task.retry.delay")
                .tag("task_type", "HTTP_CALL")
                .tag("delay_source", "RETRY_AFTER")
                .timer()).isNull();

        // 2. Workflow paused during attempt 1 -> retry delay timer must NOT be recorded for aborted wait
        TaskHandler pauseDuringAttempt = new StubHandler("SIMULATED", ctx -> {
            pauseRegistry.pause(1021L);
            return TaskHandlerResult.failed("Transient error");
        });
        DagExecutionCoordinator pauseCoord = buildCoordinator(pauseDuringAttempt);
        pauseCoord.executeDag(singleTaskEvent(1021L, "SIMULATED", 2, Map.of(
                "initialBackoffMs", 5_000L, "maxBackoffMs", 10_000L, "jitter", false
        )), 1L, "worker-1");

        assertThat(meterRegistry.find("orynx.dag.task.retry.delay")
                .tag("task_type", "SIMULATED")
                .timer()).isNull();
        assertThat(meterRegistry.get("orynx.dag.task.retry.outcomes")
                .tag("task_type", "SIMULATED")
                .tag("outcome", "PAUSED_DURING_BACKOFF")
                .counter().count()).isEqualTo(1.0);
    }

    @FunctionalInterface
    private interface AbortTrigger {
        void trigger(long workflowId, AtomicBoolean fencedFlag);
    }

    private void assertCooperativeAbortDuringBackoff(long wfId, String expectedOutcome, AbortTrigger trigger) throws Exception {
        AtomicInteger attempts = new AtomicInteger(0);
        CountDownLatch firstAttemptDone = new CountDownLatch(1);
        TaskHandler failingHandler = new StubHandler("SIMULATED", ctx -> {
            attempts.incrementAndGet();
            firstAttemptDone.countDown();
            return TaskHandlerResult.failed("Transient upstream timeout");
        });

        AtomicBoolean fencedFlag = new AtomicBoolean(false);
        when(coordinationService.isFenced(eq(wfId), anyLong(), anyString())).thenAnswer(inv -> fencedFlag.get());

        DagExecutionCoordinator coordinator = buildCoordinator(failingHandler);
        WorkflowExecutionRequestEvent event = singleTaskEvent(wfId, "SIMULATED", 3, Map.of(
                "initialBackoffMs", 15_000L,
                "maxBackoffMs", 30_000L,
                "jitter", false
        ));

        Thread triggerThread = new Thread(() -> {
            try {
                if (firstAttemptDone.await(5, TimeUnit.SECONDS)) {
                    Thread.sleep(80L);
                    trigger.trigger(wfId, fencedFlag);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        triggerThread.start();

        long start = System.currentTimeMillis();
        coordinator.executeDag(event, 1L, "worker-1");
        long elapsed = System.currentTimeMillis() - start;
        triggerThread.join(2_000L);

        assertThat(attempts.get()).isEqualTo(1);
        assertThat(elapsed).isLessThan(2_000L);
        assertThat(meterRegistry.get("orynx.dag.task.retry.outcomes")
                .tag("task_type", "SIMULATED")
                .tag("outcome", expectedOutcome)
                .counter().count()).isEqualTo(1.0);
    }

    private DagExecutionCoordinator buildCoordinator(TaskHandler handler) {
        TaskHandlerRegistry registry = new TaskHandlerRegistry(List.of(handler));
        DagExecutionCoordinator coordinator = new DagExecutionCoordinator(
                executor, properties, registry, checkpointService, eventProducer,
                cancellationRegistry, pauseRegistry, coordinationService, activeExecutionTracker,
                new ObjectMapper()
        );
        ReflectionTestUtils.setField(coordinator, "executionMetrics", executionMetrics);
        return coordinator;
    }

    private WorkflowExecutionRequestEvent singleTaskEvent(
            long wfId, String taskType, int maxRetries, Map<String, Object> retryPolicy
    ) {
        TaskExecutionRequest task = TaskExecutionRequest.builder()
                .taskKey("t1")
                .name("Task 1")
                .taskType(taskType)
                .dependsOn(List.of())
                .config(Map.of())
                .timeoutMs(5_000L)
                .maxRetries(maxRetries)
                .retryPolicy(retryPolicy)
                .executionOrder(1)
                .build();
        return WorkflowExecutionRequestEvent.builder()
                .workflowId(wfId)
                .workflowName("wf-" + wfId)
                .userId(1L)
                .executionId(wfId)
                .generation(1L)
                .tasks(List.of(task))
                .build();
    }

    private static final class StubHandler implements TaskHandler {
        private final String type;
        private final java.util.function.Function<TaskHandlerContext, TaskHandlerResult> fn;

        private StubHandler(String type, java.util.function.Function<TaskHandlerContext, TaskHandlerResult> fn) {
            this.type = type;
            this.fn = fn;
        }

        @Override
        public String getTaskType() {
            return type;
        }

        @Override
        public TaskHandlerResult execute(TaskHandlerContext context) {
            return fn.apply(context);
        }
    }
}
