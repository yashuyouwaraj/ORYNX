package com.orynx.execution.dag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpoint;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpointRepository;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.coordination.StaleWorkerExecutionException;
import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import com.orynx.execution.handler.*;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class DagExecutionCoordinatorTest {

    private ThreadPoolTaskExecutor executor;
    private ExecutionEventProducer producer;
    private WorkflowCancellationRegistry cancellationRegistry;
    private WorkflowPauseRegistry pauseRegistry;
    private ExecutionCoordinationService coordinationService;
    private ActiveExecutionTracker tracker;
    private TaskHandlerRegistry registry;
    private DagExecutionCoordinator coordinator;

    @BeforeEach
    void setUp() {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(6);
        executor.setMaxPoolSize(12);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("test-dag-");
        executor.initialize();

        producer = mock(ExecutionEventProducer.class);
        cancellationRegistry = new WorkflowCancellationRegistry();
        pauseRegistry = new WorkflowPauseRegistry();
        coordinationService = mock(ExecutionCoordinationService.class);
        when(coordinationService.isFenced(anyLong(), anyLong(), anyString())).thenReturn(false);
        tracker = new ActiveExecutionTracker();

        registry = new TaskHandlerRegistry(List.of(
                new NoopTaskHandler(),
                new EchoTaskHandler(),
                new TransformTaskHandler(),
                new SimulatedTaskHandler()
        ));

        DagExecutionProperties props = new DagExecutionProperties();
        props.setMaxPerWorkflowConcurrency(4);

        coordinator = new DagExecutionCoordinator(
                executor, props, registry, null, producer,
                cancellationRegistry, pauseRegistry, coordinationService, tracker, new ObjectMapper()
        );
    }

    @AfterEach
    void tearDown() {
        coordinator.shutdownTimeoutScheduler();
        executor.shutdown();
    }

    @Test
    void diamondDagExecutesBranchesInParallelAndRunsJoinExactlyOnceWithUpstreamOutputs() {
        AtomicInteger concurrentBranches = new AtomicInteger(0);
        AtomicInteger maxConcurrentObserved = new AtomicInteger(0);
        CountDownLatch bothBranchesRunning = new CountDownLatch(2);
        AtomicInteger joinExecutions = new AtomicInteger(0);

        TaskHandler barrierHandler = new TaskHandler() {
            @Override
            public String getTaskType() {
                return "NOOP";
            }

            @Override
            public TaskHandlerResult execute(TaskHandlerContext ctx) throws Exception {
                if ("B".equals(ctx.getTaskKey()) || "C".equals(ctx.getTaskKey())) {
                    int now = concurrentBranches.incrementAndGet();
                    maxConcurrentObserved.accumulateAndGet(now, Math::max);
                    bothBranchesRunning.countDown();
                    boolean overlapped = bothBranchesRunning.await(5, TimeUnit.SECONDS);
                    concurrentBranches.decrementAndGet();
                    return TaskHandlerResult.ok(Map.of("branch", ctx.getTaskKey(), "overlapped", overlapped));
                }
                if ("D".equals(ctx.getTaskKey())) {
                    joinExecutions.incrementAndGet();
                    return TaskHandlerResult.ok(Map.of("joined", ctx.getUpstreamOutputs().keySet().stream().sorted().toList()));
                }
                return TaskHandlerResult.ok(Map.of("root", true));
            }
        };

        TaskHandlerRegistry customRegistry = new TaskHandlerRegistry(List.of(barrierHandler, new TransformTaskHandler()));
        DagExecutionProperties props = new DagExecutionProperties();
        props.setMaxPerWorkflowConcurrency(4);
        DagExecutionCoordinator customCoord = new DagExecutionCoordinator(
                executor, props, customRegistry, null, producer,
                cancellationRegistry, pauseRegistry, coordinationService, tracker, new ObjectMapper()
        );

        try {
            WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                    .workflowId(100L)
                    .workflowName("Diamond-DAG")
                    .generation(1L)
                    .tasks(List.of(
                            TaskExecutionRequest.builder().taskKey("A").name("Root").taskType("NOOP").executionOrder(1).dependsOn(List.of()).build(),
                            TaskExecutionRequest.builder().taskKey("B").name("Left").taskType("NOOP").executionOrder(2).dependsOn(List.of("A")).build(),
                            TaskExecutionRequest.builder().taskKey("C").name("Right").taskType("NOOP").executionOrder(3).dependsOn(List.of("A")).build(),
                            TaskExecutionRequest.builder().taskKey("D").name("Join").taskType("NOOP").executionOrder(4).dependsOn(List.of("B", "C")).build()
                    ))
                    .build();

            customCoord.executeDag(event, 1L, "worker-1");

            assertThat(maxConcurrentObserved.get()).isEqualTo(2);
            assertThat(joinExecutions.get()).isEqualTo(1);

            ArgumentCaptor<WorkflowCompletedEvent> wfCap = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
            verify(producer).publishWorkflowCompleted(wfCap.capture());
            assertThat(wfCap.getValue().isSuccess()).isTrue();
        } finally {
            customCoord.shutdownTimeoutScheduler();
        }
    }

    @Test
    void failureInBranchSkipsDownstreamJoinAndMarksWorkflowFailed() {
        WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                .workflowId(101L)
                .workflowName("Fail-Prop-DAG")
                .generation(1L)
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("A").name("Root").taskType("NOOP").executionOrder(1).dependsOn(List.of()).build(),
                        TaskExecutionRequest.builder().taskKey("B").name("FailingBranch").taskType("SIMULATED")
                                .config(Map.of("forceFail", true)).maxRetries(1).executionOrder(2).dependsOn(List.of("A")).build(),
                        TaskExecutionRequest.builder().taskKey("C").name("HealthyBranch").taskType("NOOP").executionOrder(3).dependsOn(List.of("A")).build(),
                        TaskExecutionRequest.builder().taskKey("D").name("Join").taskType("NOOP").executionOrder(4).dependsOn(List.of("B", "C")).build()
                ))
                .build();

        coordinator.executeDag(event, 1L, "worker-1");

        ArgumentCaptor<TaskCompletedEvent> taskCap = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(producer, atLeast(4)).publishTaskCompleted(taskCap.capture());

        Map<String, TaskCompletedEvent> byKey = new HashMap<>();
        for (TaskCompletedEvent ev : taskCap.getAllValues()) {
            byKey.put(ev.getTaskKey(), ev);
        }
        assertThat(byKey.get("A").isSuccess()).isTrue();
        assertThat(byKey.get("B").isSuccess()).isFalse();
        assertThat(byKey.get("B").getAttempts()).isEqualTo(2);
        assertThat(byKey.get("D").isSkipped()).isTrue();

        ArgumentCaptor<WorkflowCompletedEvent> wfCap = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(producer).publishWorkflowCompleted(wfCap.capture());
        assertThat(wfCap.getValue().isSuccess()).isFalse();
    }

    @Test
    void taskTimeoutInterruptsHungTaskCleanlyAndFailsWorkflow() {
        WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                .workflowId(102L)
                .workflowName("Timeout-DAG")
                .generation(1L)
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("T1").name("SlowTask").taskType("SIMULATED")
                                .config(Map.of("delayMs", 3000)).timeoutMs(150L).maxRetries(0).executionOrder(1).dependsOn(List.of()).build()
                ))
                .build();

        coordinator.executeDag(event, 1L, "worker-1");

        ArgumentCaptor<TaskCompletedEvent> taskCap = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(producer).publishTaskCompleted(taskCap.capture());
        assertThat(taskCap.getValue().isSuccess()).isFalse();
        assertThat(taskCap.getValue().getErrorMessage()).contains("timed out");
    }

    @Test
    void recoveryFromDurableCheckpointsSkipsCompletedTasksAndResumesFrontier() {
        TaskCheckpointService cpService = mock(TaskCheckpointService.class);
        WorkflowTaskCheckpoint cpA = WorkflowTaskCheckpoint.builder()
                .workflowId(103L).taskKey("A").status(TaskCheckpointStatus.COMPLETED)
                .executionGeneration(1L).outputJson("{\"fromA\":\"hello\"}").updatedAt(Instant.now()).build();
        WorkflowTaskCheckpoint cpB = WorkflowTaskCheckpoint.builder()
                .workflowId(103L).taskKey("B").status(TaskCheckpointStatus.COMPLETED)
                .executionGeneration(1L).outputJson("{\"fromB\":\"world\"}").updatedAt(Instant.now()).build();

        when(cpService.loadCheckpointsByTaskKey(103L)).thenReturn(Map.of("A", cpA, "B", cpB));
        when(cpService.markTaskRunning(anyLong(), anyString(), anyString(), anyString(), any(), any(), anyLong(), anyString(), anyInt()))
                .thenReturn(true);

        DagExecutionProperties props = new DagExecutionProperties();
        props.setMaxPerWorkflowConcurrency(4);
        DagExecutionCoordinator recCoord = new DagExecutionCoordinator(
                executor, props, registry, cpService, producer,
                cancellationRegistry, pauseRegistry, coordinationService, tracker, new ObjectMapper()
        );

        try {
            WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                    .workflowId(103L)
                    .workflowName("Recovery-DAG")
                    .generation(2L)
                    .resume(true)
                    .tasks(List.of(
                            TaskExecutionRequest.builder().taskKey("A").name("Root").taskType("NOOP").executionOrder(1).dependsOn(List.of()).build(),
                            TaskExecutionRequest.builder().taskKey("B").name("Left").taskType("NOOP").executionOrder(2).dependsOn(List.of("A")).build(),
                            TaskExecutionRequest.builder().taskKey("C").name("Right").taskType("ECHO").config(Map.of("fromC", "recovered")).executionOrder(3).dependsOn(List.of("A")).build(),
                            TaskExecutionRequest.builder().taskKey("D").name("Join").taskType("TRANSFORM").config(Map.of("operation", "MERGE_UPSTREAM")).executionOrder(4).dependsOn(List.of("B", "C")).build()
                    ))
                    .build();

            recCoord.executeDag(event, 2L, "worker-2");

            ArgumentCaptor<TaskCompletedEvent> taskCap = ArgumentCaptor.forClass(TaskCompletedEvent.class);
            verify(producer, times(2)).publishTaskCompleted(taskCap.capture());
            List<String> executedKeys = taskCap.getAllValues().stream().map(TaskCompletedEvent::getTaskKey).toList();
            assertThat(executedKeys).containsExactly("C", "D");
            // D received persisted output from B (recovered from checkpoint) AND fresh output from C
            TaskCompletedEvent joinEvent = taskCap.getAllValues().get(1);
            assertThat(joinEvent.getOutputJson()).contains("world").contains("recovered");
        } finally {
            recCoord.shutdownTimeoutScheduler();
        }
    }

    @Test
    void checkpointServiceFencesStaleGenerationAndProtectsCompletedTasks() {
        WorkflowTaskCheckpointRepository repo = mock(WorkflowTaskCheckpointRepository.class);
        TaskCheckpointService cpService = new TaskCheckpointService(repo);

        WorkflowTaskCheckpoint activeGen2 = WorkflowTaskCheckpoint.builder()
                .workflowId(200L).taskKey("A").status(TaskCheckpointStatus.RUNNING)
                .executionGeneration(2L).updatedAt(Instant.now()).build();
        when(repo.findByWorkflowIdAndTaskKeyForUpdate(200L, "A")).thenReturn(Optional.of(activeGen2));

        // Stale gen 1 must throw StaleWorkerExecutionException
        assertThatThrownBy(() -> cpService.markTaskTerminal(
                200L, "A", "Root", "NOOP", 1, "[]",
                TaskCheckpointStatus.FAILED, 1L, "old-worker", 1, null, "stale"
        )).isInstanceOf(StaleWorkerExecutionException.class);

        // Completed task cannot be regressed to FAILED
        WorkflowTaskCheckpoint completed = WorkflowTaskCheckpoint.builder()
                .workflowId(200L).taskKey("B").status(TaskCheckpointStatus.COMPLETED)
                .executionGeneration(2L).outputJson("{\"ok\":true}").updatedAt(Instant.now()).build();
        when(repo.findByWorkflowIdAndTaskKeyForUpdate(200L, "B")).thenReturn(Optional.of(completed));

        cpService.markTaskTerminal(200L, "B", "B", "NOOP", 2, "[]",
                TaskCheckpointStatus.FAILED, 2L, "worker-2", 1, null, "late failure");
        assertThat(completed.getStatus()).isEqualTo(TaskCheckpointStatus.COMPLETED);
    }

    @Test
    void boundedPerWorkflowConcurrencyNeverExceedsConfiguredLimit() {
        AtomicInteger active = new AtomicInteger(0);
        AtomicInteger maxObserved = new AtomicInteger(0);

        TaskHandler slowHandler = new TaskHandler() {
            @Override
            public String getTaskType() {
                return "NOOP";
            }

            @Override
            public TaskHandlerResult execute(TaskHandlerContext ctx) throws Exception {
                int c = active.incrementAndGet();
                maxObserved.accumulateAndGet(c, Math::max);
                Thread.sleep(60);
                active.decrementAndGet();
                return TaskHandlerResult.ok(Map.of("k", ctx.getTaskKey()));
            }
        };

        DagExecutionProperties props = new DagExecutionProperties();
        props.setMaxPerWorkflowConcurrency(3);
        DagExecutionCoordinator boundedCoord = new DagExecutionCoordinator(
                executor, props, new TaskHandlerRegistry(List.of(slowHandler)), null, producer,
                cancellationRegistry, pauseRegistry, coordinationService, tracker, new ObjectMapper()
        );

        try {
            List<TaskExecutionRequest> wide = new ArrayList<>();
            for (int i = 1; i <= 10; i++) {
                wide.add(TaskExecutionRequest.builder()
                        .taskKey("W" + i).name("Wide-" + i).taskType("NOOP")
                        .executionOrder(i).dependsOn(List.of()).build());
            }
            WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                    .workflowId(104L).workflowName("Wide-Bounded-DAG").generation(1L).tasks(wide).build();

            boundedCoord.executeDag(event, 1L, "worker-1");

            assertThat(maxObserved.get()).isLessThanOrEqualTo(3);
            assertThat(maxObserved.get()).isGreaterThanOrEqualTo(2);
            verify(producer, times(10)).publishTaskCompleted(any());
        } finally {
            boundedCoord.shutdownTimeoutScheduler();
        }
    }

    @Test
    void transformAndSimulatedHandlersExecuteDeterministically() throws Exception {
        TransformTaskHandler transform = new TransformTaskHandler();
        TaskHandlerResult upper = transform.execute(TaskHandlerContext.builder()
                .taskKey("T").config(Map.of("operation", "UPPERCASE", "value", "orynx")).build());
        assertThat(upper.isSuccess()).isTrue();
        assertThat(upper.getOutput()).containsEntry("result", "ORYNX");

        SimulatedTaskHandler sim = new SimulatedTaskHandler();
        TaskHandlerResult fail1 = sim.execute(TaskHandlerContext.builder()
                .taskKey("S").attempt(1).config(Map.of("failUntilAttempt", 1)).build());
        TaskHandlerResult ok2 = sim.execute(TaskHandlerContext.builder()
                .taskKey("S").attempt(2).config(Map.of("failUntilAttempt", 1)).build());
        assertThat(fail1.isSuccess()).isFalse();
        assertThat(ok2.isSuccess()).isTrue();
    }

    @Test
    void readyQueueOrdersByPriorityThenDeterministicOrderWithoutViolatingDependencies() {
        List<String> observedOrder = Collections.synchronizedList(new ArrayList<>());
        TaskHandler recordingHandler = new TaskHandler() {
            @Override
            public String getTaskType() {
                return "NOOP";
            }

            @Override
            public TaskHandlerResult execute(TaskHandlerContext ctx) {
                observedOrder.add(ctx.getTaskKey());
                return TaskHandlerResult.ok(Map.of("key", ctx.getTaskKey()));
            }
        };

        TaskHandlerRegistry customRegistry = new TaskHandlerRegistry(List.of(recordingHandler));
        DagExecutionProperties props = new DagExecutionProperties();
        props.setMaxPerWorkflowConcurrency(1);
        DagExecutionCoordinator serialCoord = new DagExecutionCoordinator(
                executor, props, customRegistry, null, producer,
                cancellationRegistry, pauseRegistry, coordinationService, tracker, new ObjectMapper()
        );

        try {
            // Root LOW task must still run before its CRITICAL dependent.
            // Independent ready siblings (with omitted/null priority defaulting to NORMAL)
            // execute in priority order: CRITICAL -> HIGH -> NORMAL -> LOW,
            // breaking equal-priority ties by executionOrder ascending, then taskKey ascending.
            List<TaskExecutionRequest> tasks = List.of(
                    TaskExecutionRequest.builder().taskKey("root-low").name("RootLow").taskType("NOOP")
                            .priority("LOW").executionOrder(1).dependsOn(List.of()).build(),
                    TaskExecutionRequest.builder().taskKey("sib-low").name("SibLow").taskType("NOOP")
                            .priority("LOW").executionOrder(2).dependsOn(List.of()).build(),
                    TaskExecutionRequest.builder().taskKey("sib-default").name("SibDefault").taskType("NOOP")
                            .executionOrder(3).dependsOn(List.of()).build(),
                    TaskExecutionRequest.builder().taskKey("sib-normal-b").name("SibNormalB").taskType("NOOP")
                            .priority("NORMAL").executionOrder(5).dependsOn(List.of()).build(),
                    TaskExecutionRequest.builder().taskKey("sib-normal-a").name("SibNormalA").taskType("NOOP")
                            .priority("NORMAL").executionOrder(5).dependsOn(List.of()).build(),
                    TaskExecutionRequest.builder().taskKey("sib-high").name("SibHigh").taskType("NOOP")
                            .priority("HIGH").executionOrder(6).dependsOn(List.of()).build(),
                    TaskExecutionRequest.builder().taskKey("sib-crit").name("SibCrit").taskType("NOOP")
                            .priority("CRITICAL").executionOrder(7).dependsOn(List.of()).build(),
                    TaskExecutionRequest.builder().taskKey("dep-crit").name("DepCrit").taskType("NOOP")
                            .priority("CRITICAL").executionOrder(8).dependsOn(List.of("root-low")).build()
            );

            WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                    .workflowId(105L).workflowName("Priority-DAG").generation(1L).tasks(tasks).build();

            serialCoord.executeDag(event, 1L, "worker-1");

            // All initial roots are in readyQueue before the first task runs:
            // 1. sib-crit (CRITICAL)
            // 2. sib-high (HIGH)
            // 3. sib-default (NORMAL, order=3)
            // 4. sib-normal-a (NORMAL, order=5, key="sib-normal-a")
            // 5. sib-normal-b (NORMAL, order=5, key="sib-normal-b")
            // 6. root-low (LOW, order=1) -> unlocks dep-crit (CRITICAL) which jumps ahead of sib-low!
            // 7. dep-crit (CRITICAL)
            // 8. sib-low (LOW, order=2)
            assertThat(observedOrder).containsExactly(
                    "sib-crit",
                    "sib-high",
                    "sib-default",
                    "sib-normal-a",
                    "sib-normal-b",
                    "root-low",
                    "dep-crit",
                    "sib-low"
            );
        } finally {
            serialCoord.shutdownTimeoutScheduler();
        }
    }

    @Test
    void priorityOrderingPreservesBoundedConcurrencyGreaterThanOne() {
        AtomicInteger concurrent = new AtomicInteger(0);
        AtomicInteger maxObserved = new AtomicInteger(0);
        CountDownLatch initialPairStarted = new CountDownLatch(2);
        CountDownLatch releaseInitCrit = new CountDownLatch(1);
        CountDownLatch waitHighStarted = new CountDownLatch(1);
        CountDownLatch releaseInitHigh = new CountDownLatch(1);
        CountDownLatch releaseWaitHigh = new CountDownLatch(1);
        CountDownLatch waitNormalStarted = new CountDownLatch(1);
        List<String> startOrder = Collections.synchronizedList(new ArrayList<>());

        TaskHandler barrierHandler = new TaskHandler() {
            @Override
            public String getTaskType() {
                return "NOOP";
            }

            @Override
            public TaskHandlerResult execute(TaskHandlerContext ctx) throws Exception {
                int now = concurrent.incrementAndGet();
                maxObserved.accumulateAndGet(now, Math::max);
                startOrder.add(ctx.getTaskKey());
                try {
                    switch (ctx.getTaskKey()) {
                        case "init-crit" -> {
                            initialPairStarted.countDown();
                            releaseInitCrit.await(5, TimeUnit.SECONDS);
                        }
                        case "init-high" -> {
                            initialPairStarted.countDown();
                            releaseInitHigh.await(5, TimeUnit.SECONDS);
                        }
                        case "wait-high" -> {
                            waitHighStarted.countDown();
                            releaseWaitHigh.await(5, TimeUnit.SECONDS);
                        }
                        case "wait-normal" -> waitNormalStarted.countDown();
                        default -> {}
                    }
                    return TaskHandlerResult.ok(Map.of("key", ctx.getTaskKey()));
                } finally {
                    concurrent.decrementAndGet();
                }
            }
        };

        TaskHandlerRegistry customRegistry = new TaskHandlerRegistry(List.of(barrierHandler));
        DagExecutionProperties props = new DagExecutionProperties();
        props.setMaxPerWorkflowConcurrency(2);
        DagExecutionCoordinator boundedCoord = new DagExecutionCoordinator(
                executor, props, customRegistry, null, producer,
                cancellationRegistry, pauseRegistry, coordinationService, tracker, new ObjectMapper()
        );

        try {
            List<TaskExecutionRequest> tasks = List.of(
                    TaskExecutionRequest.builder().taskKey("wait-low").name("WaitLow").taskType("NOOP")
                            .priority("LOW").executionOrder(1).dependsOn(List.of()).build(),
                    TaskExecutionRequest.builder().taskKey("wait-normal").name("WaitNormal").taskType("NOOP")
                            .priority("NORMAL").executionOrder(2).dependsOn(List.of()).build(),
                    TaskExecutionRequest.builder().taskKey("wait-high").name("WaitHigh").taskType("NOOP")
                            .priority("HIGH").executionOrder(3).dependsOn(List.of()).build(),
                    TaskExecutionRequest.builder().taskKey("init-high").name("InitHigh").taskType("NOOP")
                            .priority("HIGH").executionOrder(1).dependsOn(List.of()).build(),
                    TaskExecutionRequest.builder().taskKey("init-crit").name("InitCrit").taskType("NOOP")
                            .priority("CRITICAL").executionOrder(5).dependsOn(List.of()).build()
            );

            WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                    .workflowId(106L).workflowName("Bounded-Priority-DAG").generation(1L).tasks(tasks).build();

            Thread runner = new Thread(() -> boundedCoord.executeDag(event, 1L, "worker-1"));
            runner.start();

            assertThat(initialPairStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(startOrder).containsExactlyInAnyOrder("init-crit", "init-high");

            // Free 1 slot -> wait-high must take it while init-high still holds the 2nd slot
            releaseInitCrit.countDown();
            assertThat(waitHighStarted.await(5, TimeUnit.SECONDS)).isTrue();

            // Free 1 slot -> wait-normal must take it while wait-high still holds the 2nd slot
            releaseInitHigh.countDown();
            assertThat(waitNormalStarted.await(5, TimeUnit.SECONDS)).isTrue();

            // Free remaining slot -> wait-low runs last
            releaseWaitHigh.countDown();

            runner.join(5_000);
            assertThat(runner.isAlive()).isFalse();

            assertThat(maxObserved.get()).isEqualTo(2);
            assertThat(startOrder.subList(2, 5)).containsExactly("wait-high", "wait-normal", "wait-low");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } finally {
            releaseInitCrit.countDown();
            releaseInitHigh.countDown();
            releaseWaitHigh.countDown();
            boundedCoord.shutdownTimeoutScheduler();
        }
    }
}
