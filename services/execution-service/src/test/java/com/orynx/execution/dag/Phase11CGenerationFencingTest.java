package com.orynx.execution.dag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import com.orynx.execution.handler.AgentExecutionTaskHandler;
import com.orynx.execution.handler.AgentExecutionTaskHandler.ModelResponse;
import com.orynx.execution.handler.TaskHandlerRegistry;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Phase 11C: Deterministic generation-fencing tests around the AGENT_EXECUTION
 * model-provider invocation boundary (pre-invoke skip vs mid-flight fence).
 */
class Phase11CGenerationFencingTest {

    private ThreadPoolTaskExecutor executor;
    private ExecutionEventProducer producer;
    private ExecutionCoordinationService coordinationService;
    private ActiveExecutionTracker tracker;

    @BeforeEach
    void setUp() {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("p11c-dag-");
        executor.initialize();

        producer = mock(ExecutionEventProducer.class);
        coordinationService = mock(ExecutionCoordinationService.class);
        tracker = new ActiveExecutionTracker();
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
    }

    private WorkflowExecutionRequestEvent agentEvent(long wfId, long gen) {
        return WorkflowExecutionRequestEvent.builder()
                .workflowId(wfId)
                .userId(10L)
                .workflowName("P11C Fencing")
                .executionMode("NORMAL")
                .generation(gen)
                .tasks(List.of(TaskExecutionRequest.builder()
                        .taskKey("analyze")
                        .name("Analyze")
                        .taskType("AGENT_EXECUTION")
                        .agentKey("agent-1")
                        .executionOrder(1)
                        .maxRetries(0)
                        .timeoutMs(5_000L)
                        .config(Map.of("prompt", "check", "acceptanceCriteria", List.of("ok")))
                        .build()))
                .agents(Map.of("agent-1", Map.of(
                        "userId", 10L,
                        "role", "ANALYST",
                        "status", "ACTIVE",
                        "allowedCapabilities", List.of()
                )))
                .build();
    }

    @Test
    void fencedWorkerSkipsModelProviderInvocationCompletelyBeforeInvoke() {
        AtomicInteger modelCalls = new AtomicInteger(0);
        AgentExecutionTaskHandler agentHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "test-key", "m",
                (u, k, m, p, t) -> {
                    modelCalls.incrementAndGet();
                    return new ModelResponse(200,
                            "{\"choices\":[{\"message\":{\"content\":\"{\\\"status\\\":\\\"COMPLETED\\\",\\\"summary\\\":\\\"ok\\\",\\\"criteriaSatisfied\\\":[\\\"ok\\\"]}\"}}]}");
                }
        );

        DagExecutionCoordinator coordinator = new DagExecutionCoordinator(
                executor, new DagExecutionProperties(), new TaskHandlerRegistry(List.of(agentHandler)),
                null, producer, new WorkflowCancellationRegistry(), new WorkflowPauseRegistry(),
                coordinationService, tracker, new ObjectMapper()
        );
        try {
            when(coordinationService.isFenced(500L, 1L, "stale-worker")).thenReturn(true);
            coordinator.executeDag(agentEvent(500L, 1L), 1L, "stale-worker");

            assertThat(modelCalls.get()).isZero();
            verify(producer, never()).publishTaskCompleted(any());
            verify(producer, never()).publishWorkflowCompleted(any());

            // Worker B under generation 2 executes cleanly
            when(coordinationService.isFenced(500L, 2L, "healthy-worker")).thenReturn(false);
            coordinator.executeDag(agentEvent(500L, 2L), 2L, "healthy-worker");

            assertThat(modelCalls.get()).isEqualTo(1);
            verify(producer, times(1)).publishTaskCompleted(any());
            verify(producer, times(1)).publishWorkflowCompleted(any());
        } finally {
            coordinator.shutdownTimeoutScheduler();
        }
    }

    @Test
    void midFlightFencedWorkerSuppressesStaleCompletionEventsAfterProviderReturns() {
        AtomicBoolean fenced = new AtomicBoolean(false);
        AtomicInteger modelCalls = new AtomicInteger(0);
        CountDownLatch enteredProvider = new CountDownLatch(1);
        CountDownLatch releaseProvider = new CountDownLatch(1);

        AgentExecutionTaskHandler agentHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "test-key", "m",
                (u, k, m, p, t) -> {
                    modelCalls.incrementAndGet();
                    enteredProvider.countDown();
                    releaseProvider.await(5, TimeUnit.SECONDS);
                    return new ModelResponse(200,
                            "{\"choices\":[{\"message\":{\"content\":\"{\\\"status\\\":\\\"COMPLETED\\\",\\\"summary\\\":\\\"stale\\\",\\\"criteriaSatisfied\\\":[\\\"ok\\\"]}\"}}]}");
                }
        );

        DagExecutionCoordinator coordinator = new DagExecutionCoordinator(
                executor, new DagExecutionProperties(), new TaskHandlerRegistry(List.of(agentHandler)),
                null, producer, new WorkflowCancellationRegistry(), new WorkflowPauseRegistry(),
                coordinationService, tracker, new ObjectMapper()
        );
        try {
            when(coordinationService.isFenced(501L, 1L, "worker-a")).thenAnswer(i -> fenced.get());

            Thread workerA = new Thread(() -> coordinator.executeDag(agentEvent(501L, 1L), 1L, "worker-a"));
            workerA.start();

            try {
                assertThat(enteredProvider.await(5, TimeUnit.SECONDS)).isTrue();
                // Recovery reclaims generation 2 while Worker A's HTTP call is already in flight
                fenced.set(true);
                releaseProvider.countDown();
                workerA.join(5_000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            }

            // Documented boundary: already-dispatched HTTP call finishes,
            // but stale worker's completion & workflow events are completely suppressed.
            assertThat(modelCalls.get()).isEqualTo(1);
            verify(producer, never()).publishTaskCompleted(any());
            verify(producer, never()).publishWorkflowCompleted(any());
        } finally {
            releaseProvider.countDown();
            coordinator.shutdownTimeoutScheduler();
        }
    }
}
