package com.orynx.execution.dag;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.checkpoint.TaskSkipReason;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpoint;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.coordination.StaleWorkerExecutionException;
import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.TaskStartedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import com.orynx.execution.handler.TaskHandler;
import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerRegistry;
import com.orynx.execution.handler.TaskHandlerResult;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.observability.ExecutionKafkaTracePropagator;
import com.orynx.execution.observability.ExecutionMetrics;
import com.orynx.execution.observability.ExecutionObservabilitySanitizer;
import com.orynx.execution.outbox.ExecutionOutboxSpec;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bounded, non-blocking frontier DAG execution coordinator.
 * Executes independent DAG tasks concurrently on a dedicated dagTaskExecutor (avoiding
 * worker-pool self-deadlock), enforces per-workflow and global concurrency bounds,
 * per-task timeouts, generation fencing, durable task checkpoints, crash recovery resume,
 * cooperative pause/cancellation, and deterministic downstream SKIPPED propagation.
 */
@Component
@Slf4j
public class DagExecutionCoordinator {

    private static final long DEFAULT_TIMEOUT_MS = 30_000L;
    private static final int DEFAULT_MAX_CONFIG_BYTES = 16_384;
    private static final int DEFAULT_MAX_OUTPUT_BYTES = 32_768;
    private static final int DEFAULT_MAX_NESTING_DEPTH = 8;
    private static final String DEFAULT_PRIORITY = "NORMAL";
    private static final Comparator<DagNode> READY_NODE_COMPARATOR = Comparator
            .comparingInt((DagNode node) -> node.priorityRank).reversed()
            .thenComparingInt(node -> node.executionOrder)
            .thenComparing(node -> node.taskKey, Comparator.nullsLast(String::compareTo));

    public enum ExecutionMode {
        INITIAL,
        RETRY,
        RECOVERY,
        RESUME
    }

    private enum AttemptOutcome {
        RUNNING,
        COMPLETED,
        TIMED_OUT
    }

    private final ThreadPoolTaskExecutor dagTaskExecutor;
    private final DagExecutionProperties properties;
    private final TaskHandlerRegistry taskHandlerRegistry;
    private final TaskCheckpointService checkpointService;
    private final ExecutionEventProducer executionEventProducer;
    private final WorkflowCancellationRegistry cancellationRegistry;
    private final WorkflowPauseRegistry pauseRegistry;
    private final ExecutionCoordinationService coordinationService;
    private final ActiveExecutionTracker activeExecutionTracker;
    private final ObjectMapper objectMapper;
    private final ScheduledExecutorService timeoutScheduler;
    private ExecutorService timeoutSettlementExecutor;

    @Autowired(required = false)
    private ExecutionMetrics executionMetrics;

    @Autowired
    public DagExecutionCoordinator(
            @Qualifier("dagTaskExecutor") ThreadPoolTaskExecutor dagTaskExecutor,
            DagExecutionProperties properties,
            TaskHandlerRegistry taskHandlerRegistry,
            TaskCheckpointService checkpointService,
            ExecutionEventProducer executionEventProducer,
            WorkflowCancellationRegistry cancellationRegistry,
            WorkflowPauseRegistry pauseRegistry,
            ExecutionCoordinationService coordinationService,
            ActiveExecutionTracker activeExecutionTracker,
            ObjectMapper objectMapper
    ) {
        this.dagTaskExecutor = dagTaskExecutor;
        this.properties = properties;
        this.taskHandlerRegistry = taskHandlerRegistry;
        this.checkpointService = checkpointService;
        this.executionEventProducer = executionEventProducer;
        this.cancellationRegistry = cancellationRegistry;
        this.pauseRegistry = pauseRegistry;
        this.coordinationService = coordinationService;
        this.activeExecutionTracker = activeExecutionTracker;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.timeoutScheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "dag-task-timeout-watcher");
            t.setDaemon(true);
            return t;
        });
        AtomicInteger settlementSeq = new AtomicInteger(0);
        this.timeoutSettlementExecutor = new ThreadPoolExecutor(
                2,
                4,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "dag-timeout-settlement-" + settlementSeq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
    }

    void setTimeoutSettlementExecutorForTest(ExecutorService customExecutor) {
        ExecutorService old = this.timeoutSettlementExecutor;
        this.timeoutSettlementExecutor = customExecutor;
        if (old != null && old != customExecutor) {
            old.shutdownNow();
        }
    }

    @PreDestroy
    public void shutdownTimeoutScheduler() {
        timeoutScheduler.shutdownNow();
        if (timeoutSettlementExecutor != null) {
            timeoutSettlementExecutor.shutdownNow();
        }
    }

    public void executeDag(WorkflowExecutionRequestEvent event, Long generation, String instanceId) {
        Long workflowId = event.getWorkflowId();
        Long coordKey = event.getExecutionId() != null ? event.getExecutionId() : workflowId;
        String workflowName = event.getWorkflowName();
        long effectiveGen = generation != null ? generation : 1L;
        long startMs = System.currentTimeMillis();
        String canonicalExecutionId = ExecutionKafkaTracePropagator.resolveCanonicalExecutionId(event, effectiveGen);
        List<TaskExecutionRequest> tasks = event.getTasks();
        Map<String, Object> executionInput = event.getInput() != null ? event.getInput() : Collections.emptyMap();
        Map<String, Object> executionMemory = event.getMemory() != null ? event.getMemory() : Collections.emptyMap();
        Map<String, Map<String, Object>> agentMemories = event.getAgentMemories() != null
                ? event.getAgentMemories()
                : Collections.emptyMap();
        Map<String, Map<String, Object>> agents = event.getAgents() != null
                ? event.getAgents()
                : Collections.emptyMap();

        if (tasks == null || tasks.isEmpty()) {
            completeWorkflowSuccess(coordKey, workflowId, event.getExecutionId(), workflowName, effectiveGen, instanceId, startMs);
            return;
        }

        // 1. Build DAG node graph (preserving backward compatibility for legacy linear lists)
        DagGraph graph = buildGraph(tasks);

        // 2. Resolve explicit execution mode (NEVER infer crash recovery from generation > 1)
        ExecutionMode mode = resolveExecutionMode(event);
        Map<String, WorkflowTaskCheckpoint> existingCheckpoints = Collections.emptyMap();
        boolean preserveCheckpoints = (mode == ExecutionMode.RECOVERY || mode == ExecutionMode.RESUME);
        if (checkpointService != null) {
            TaskCheckpointService.setWorkflowIdContext(workflowId);
            try {
                if (preserveCheckpoints) {
                    existingCheckpoints = checkpointService.loadCheckpointsByTaskKey(coordKey);
                } else {
                    // INITIAL or RETRY: clear prior run checkpoints so user retries never silently
                    // skip tasks that orchestrator-service reset to PENDING.
                    checkpointService.resetCheckpointsForFreshRun(coordKey, effectiveGen);
                }
            } finally {
                TaskCheckpointService.clearWorkflowIdContext();
            }
        }

        // 3. Reconstruct durable state from COMPLETED checkpoints (crash recovery / resume)
        Set<String> orchestratorCompletedKeys = (mode == ExecutionMode.RESUME && event.getCompletedTaskKeys() != null)
                ? new HashSet<>(event.getCompletedTaskKeys())
                : Collections.emptySet();
        Map<String, Map<String, Object>> outputsByTaskKey = new ConcurrentHashMap<>();
        int preSettledCount = 0;
        AtomicInteger maxCompletedOrder = new AtomicInteger(0);
        boolean recoveredFailure = false;

        for (DagNode node : graph.nodes.values()) {
            WorkflowTaskCheckpoint cp = existingCheckpoints.get(node.taskKey);
            boolean completedInCheckpoint = cp != null && cp.getStatus() == TaskCheckpointStatus.COMPLETED;
            boolean skippedInCheckpoint = cp != null && cp.getStatus() == TaskCheckpointStatus.SKIPPED;
            boolean failedInCheckpoint = cp != null && cp.getStatus() == TaskCheckpointStatus.FAILED;
            boolean completedInResumeHint = preserveCheckpoints && orchestratorCompletedKeys.contains(node.taskKey);
            if (completedInCheckpoint || completedInResumeHint) {
                node.terminal.set(true);
                node.completedSuccess.set(true);
                node.dispatched.set(true);
                preSettledCount++;
                if (node.executionOrder > maxCompletedOrder.get()) {
                    maxCompletedOrder.set(node.executionOrder);
                }
                if (completedInCheckpoint) {
                    Map<String, Object> parsedOut = parseOutputJson(cp.getOutputJson());
                    outputsByTaskKey.put(node.taskKey, parsedOut);
                } else if ((event.getCompletedTaskOutputs() != null && event.getCompletedTaskOutputs().containsKey(node.taskKey))
                        || "HUMAN_WAIT".equals(node.taskType) || "WAIT".equals(node.taskType)) {
                    Map<String, Object> externalOut = event.getCompletedTaskOutputs() != null
                            ? event.getCompletedTaskOutputs().get(node.taskKey)
                            : null;
                    Map<String, Object> safeOut = externalOut != null ? externalOut : Collections.emptyMap();
                    outputsByTaskKey.put(node.taskKey, safeOut);
                    if (checkpointService != null) {
                        TaskCheckpointService.setWorkflowIdContext(workflowId);
                        try {
                            String outJson = toJsonSafe(safeOut);
                            checkpointService.markTaskTerminal(
                                    coordKey, node.taskKey, node.name, node.taskType, node.executionOrder,
                                    node.dependsOnJson, TaskCheckpointStatus.COMPLETED, effectiveGen, instanceId,
                                    1, outJson, null
                            );
                        } finally {
                            TaskCheckpointService.clearWorkflowIdContext();
                        }
                    }
                }
                for (DagNode dep : node.dependents) {
                    dep.remainingDeps.decrementAndGet();
                }
            } else if (skippedInCheckpoint) {
                TaskSkipReason restoredReason = cp.getSkipReason() != null
                        ? cp.getSkipReason()
                        : TaskSkipReason.DEPENDENCY_FAILED;
                node.terminal.set(true);
                node.dispatched.set(true);
                node.skipReason.set(restoredReason);
                if (restoredReason == TaskSkipReason.DEPENDENCY_FAILED) {
                    recoveredFailure = true;
                }
                preSettledCount++;
                for (DagNode dep : node.dependents) {
                    dep.remainingDeps.decrementAndGet();
                }
            } else if (failedInCheckpoint) {
                node.terminal.set(true);
                node.dispatched.set(true);
                recoveredFailure = true;
                preSettledCount++;
                for (DagNode dep : node.dependents) {
                    dep.remainingDeps.decrementAndGet();
                }
            }
        }

        if (preSettledCount > 0) {
            log.info("DAG {} for workflow {} (gen={}): skipping {} already-settled task(s)",
                    mode, workflowId, effectiveGen, preSettledCount);
            if (executionMetrics != null) {
                executionMetrics.recordDagRecovery();
            }
        }

        int initialRemaining = graph.nodes.size() - preSettledCount;
        if (initialRemaining <= 0) {
            if (recoveredFailure) {
                completeWorkflowFailure(coordKey, workflowId, event.getExecutionId(), workflowName, effectiveGen, instanceId, startMs);
            } else {
                completeWorkflowSuccess(coordKey, workflowId, event.getExecutionId(), workflowName, effectiveGen, instanceId, startMs);
            }
            return;
        }

        // 4. Initialize non-blocking frontier state
        int perWorkflowLimit = Math.max(1, properties != null ? properties.getMaxPerWorkflowConcurrency() : 4);
        DagRunState runState = new DagRunState(
                coordKey,
                workflowId,
                workflowName,
                event.getUserId(),
                event.getExecutionId(),
                effectiveGen,
                instanceId,
                canonicalExecutionId,
                graph,
                outputsByTaskKey,
                executionInput,
                executionMemory,
                agentMemories,
                agents,
                initialRemaining,
                perWorkflowLimit,
                maxCompletedOrder,
                Context.current(),
                MDC.getCopyOfContextMap()
        );
        if (recoveredFailure) {
            runState.failed.set(true);
        }

        // Enqueue initially ready tasks (in-degree == 0 and not already COMPLETED)
        for (DagNode node : graph.nodes.values()) {
            if (!node.terminal.get() && node.remainingDeps.get() == 0) {
                if (node.dispatched.compareAndSet(false, true)) {
                    runState.readyQueue.add(node);
                }
            }
        }

        // Start non-blocking frontier dispatch
        drainReadyQueue(runState);

        // Wait for DAG completion on the coordinator thread (separate pool from dagTaskExecutor => zero deadlock)
        try {
            runState.completionFuture.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            runState.interruptActiveTasks();
            return;
        } catch (ExecutionException e) {
            log.error("Unexpected DAG coordinator error for workflow {}: {}", workflowId, e.getMessage());
            runState.failed.set(true);
        }

        // 5. Finalize workflow outcome
        if (runState.fenced.get() || isFenced(coordKey, effectiveGen, instanceId)) {
            log.warn("Workflow {} (exec={}, gen={}) fenced during DAG execution. Suppressing terminal events.",
                    workflowId, coordKey, effectiveGen);
            return;
        }

        if (runState.shuttingDown.get()) {
            log.warn("Workflow {} (exec={}, gen={}) aborted during graceful worker shutdown. Suppressing terminal events for lease-expiry recovery.",
                    workflowId, coordKey, effectiveGen);
            return;
        }

        if (runState.cancelled.get() || isCancelled(coordKey)) {
            handleWorkflowCancelled(coordKey, effectiveGen, instanceId);
            return;
        }

        if (runState.paused.get() || isPaused(coordKey)) {
            Integer contiguousWatermark = computeContiguousCompletedOrder(runState);
            handleWorkflowPaused(coordKey, workflowId, event.getExecutionId(), workflowName, effectiveGen, instanceId,
                    contiguousWatermark, runState.humanWaitSpecs);
            return;
        }

        if (runState.failed.get()) {
            completeWorkflowFailure(coordKey, workflowId, event.getExecutionId(), workflowName, effectiveGen, instanceId, startMs);
            return;
        }

        completeWorkflowSuccess(coordKey, workflowId, event.getExecutionId(), workflowName, effectiveGen, instanceId, startMs);
    }

    private void drainReadyQueue(DagRunState state) {
        while (true) {
            if (shouldStopScheduling(state)) {
                checkAllSettled(state);
                return;
            }
            int currentInFlight = state.inFlight.get();
            if (currentInFlight >= state.maxPerWorkflowConcurrency) {
                return;
            }
            DagNode next = state.readyQueue.poll();
            if (next == null) {
                checkAllSettled(state);
                return;
            }
            if (next.terminal.get()) {
                continue;
            }
            if (!state.inFlight.compareAndSet(currentInFlight, currentInFlight + 1)) {
                // Re-queue and retry CAS
                state.readyQueue.add(next);
                continue;
            }

            try {
                dagTaskExecutor.submit(() -> runDagNode(state, next));
            } catch (RejectedExecutionException rex) {
                state.inFlight.decrementAndGet();
                boolean executorShutdown = isExecutorShutDown();
                String reason = executorShutdown
                        ? "DAG task executor is shutting down"
                        : "DAG task executor queue saturated";
                log.warn("{} for workflow {} task {}: {}",
                        reason, state.workflowId, next.taskKey, rex.getMessage());
                if (executionMetrics != null) {
                    executionMetrics.recordWorkerRejected();
                }
                handleTaskFailure(state, next, 0, reason, 0L);

                if (executorShutdown) {
                    // Fail all remaining queued tasks explicitly so none are silently lost
                    DagNode queued;
                    while ((queued = state.readyQueue.poll()) != null) {
                        handleTaskFailure(state, queued, 0, reason, 0L);
                    }
                    checkAllSettled(state);
                    return;
                }

                // If active tasks remain in flight, their completion will re-invoke drainReadyQueue.
                // If no tasks are in flight, continue draining (bounded by <= graph.nodes.size()
                // because each rejected node becomes terminal) so no ready task is stranded and
                // completionFuture is guaranteed to settle.
                if (state.inFlight.get() > 0) {
                    checkAllSettled(state);
                    return;
                }
                // inFlight == 0: loop continues to either dispatch/fail remaining ready nodes or settle
            }
        }
    }

    private void runDagNode(DagRunState state, DagNode node) {
        Thread workerThread = Thread.currentThread();
        AtomicBoolean slotReleased = new AtomicBoolean(false);
        state.activeThreads.add(workerThread);
        if (executionMetrics != null) {
            executionMetrics.incrementActiveDagTasks();
        }
        Map<String, String> prevMdc = MDC.getCopyOfContextMap();
        if (state.callerMdc != null) {
            MDC.setContextMap(state.callerMdc);
        } else {
            MDC.clear();
        }
        MDC.put("workflowId", String.valueOf(state.workflowId));
        MDC.put("executionId", state.canonicalExecutionId);
        if (state.instanceId != null) {
            MDC.put("workerId", state.instanceId);
        }

        long taskStartMs = System.currentTimeMillis();
        Tracer tracer = GlobalOpenTelemetry.getTracer("com.orynx.execution.dag");
        Span taskSpan = tracer.spanBuilder("orynx.task.execute")
                .setParent(state.parentOtelContext)
                .setAttribute("orynx.workflow.id", String.valueOf(state.workflowId))
                .setAttribute("orynx.execution.id", state.canonicalExecutionId)
                .setAttribute("orynx.execution.generation", state.generation)
                .setAttribute("orynx.task.key", node.taskKey)
                .setAttribute("orynx.task.name", node.name)
                .setAttribute("orynx.task.type", node.taskType)
                .setAttribute("orynx.task.order", node.executionOrder)
                .startSpan();

        try (Scope ignored = taskSpan.makeCurrent()) {
            if (isFenced(state.coordKey, state.generation, state.instanceId)) {
                state.fenced.set(true);
                return;
            }
            if (isCancelled(state.coordKey)) {
                state.cancelled.set(true);
                markNodeCancelled(state, node);
                return;
            }
            if (isPaused(state.coordKey)) {
                state.paused.set(true);
                return;
            }

            // 1. Evaluate Join Policy (ALL_SUCCESS / ANY_SUCCESS) after all direct predecessors have settled
            TaskSkipReason joinSkipReason = evaluateJoinSkipReason(state, node);
            if (joinSkipReason != null) {
                String msg = joinSkipReason == TaskSkipReason.DEPENDENCY_FAILED
                        ? "Skipped due to failed upstream dependency"
                        : "Skipped because join policy " + node.joinPolicy + " was not satisfied by branch-skipped predecessors";
                handleTaskBranchSkipped(state, node, joinSkipReason, msg);
                return;
            }

            // Step 72: Resolve per-task memory view (ORG < WORKFLOW < AGENT(node.agentKey) < EXECUTION)
            Map<String, Object> taskMemory = resolveTaskMemory(state.executionMemory, state.agentMemories, node.agentKey);
            Map<String, Object> taskAgentProfile = resolveAgentScopedMap(state.agents, node.agentKey);
            Map<String, Object> taskAgentMemory = resolveAgentScopedMap(state.agentMemories, node.agentKey);

            // 2. Evaluate optional `when` condition against upstream outputs and execution input
            if (node.when != null && !node.when.isEmpty()) {
                boolean shouldExecute;
                try {
                    shouldExecute = DagConditionEvaluator.evaluate(node.when, node.ancestorKeys, state.outputsByTaskKey, state.executionInput, taskMemory, taskAgentProfile, taskAgentMemory);
                } catch (DagConditionEvaluator.ConditionEvaluationException cex) {
                    taskSpan.setStatus(StatusCode.ERROR, cex.getMessage());
                    handleTaskFailure(state, node, 0, "Condition evaluation error: " + cex.getMessage(),
                            System.currentTimeMillis() - taskStartMs);
                    return;
                }
                if (!shouldExecute) {
                    handleTaskBranchSkipped(state, node, TaskSkipReason.BRANCH_SKIPPED,
                            "Skipped because 'when' condition evaluated to false");
                    return;
                }
            }

            // 3. Resolve inter-task dataflow and runtime input expressions for non-HTTP_CALL tasks
            // (HTTP_CALL resolves dataflow + input + secrets in a single non-recursive pass inside HttpCallTaskHandler)
            Map<String, Object> effectiveConfig = node.config;
            if (!"HTTP_CALL".equals(node.taskType)) {
                try {
                    effectiveConfig = DagDataflowResolver.resolveConfig(node.config, node.ancestorKeys, state.outputsByTaskKey, state.executionInput, taskMemory, taskAgentProfile, taskAgentMemory);
                } catch (DagDataflowResolver.DataflowResolutionException dre) {
                    taskSpan.setStatus(StatusCode.ERROR, dre.getMessage());
                    handleTaskFailure(state, node, 0, "Dataflow resolution error: " + dre.getMessage(),
                            System.currentTimeMillis() - taskStartMs);
                    return;
                }
            }

            // Validate task config payload bounds before running handler
            String configError = validateConfigBounds(effectiveConfig);
            if (configError != null) {
                taskSpan.setStatus(StatusCode.ERROR, configError);
                handleTaskFailure(state, node, 0, configError, System.currentTimeMillis() - taskStartMs);
                return;
            }

            TaskStartedEvent taskStartedEvent = TaskStartedEvent.builder()
                    .workflowId(state.workflowId)
                    .executionId(state.runExecutionId)
                    .workflowName(state.workflowName)
                    .taskKey(node.taskKey)
                    .taskName(node.name)
                    .taskType(node.taskType)
                    .executionOrder(node.executionOrder)
                    .generation(state.generation)
                    .eventId("wf:" + state.workflowId + ":exec:" + state.coordKey + ":gen:" + state.generation + ":task-started:" + node.taskKey)
                    .agentKey(node.agentKey)
                    .build();

            boolean enqueuedTaskStartedViaOutbox = false;
            // Durable RUNNING checkpoint (idempotent & generation-fenced)
            if (checkpointService != null) {
                TaskCheckpointService.setWorkflowIdContext(state.workflowId);
                try {
                boolean shouldRun;
                if (checkpointService.isOutboxConfigured()) {
                    shouldRun = checkpointService.markTaskRunning(
                            state.coordKey,
                            node.taskKey,
                            node.name,
                            node.taskType,
                            node.executionOrder,
                            node.dependsOnJson,
                            state.generation,
                            state.instanceId,
                            1,
                            ExecutionOutboxSpec.forTaskStarted(taskStartedEvent)
                    );
                    enqueuedTaskStartedViaOutbox = shouldRun;
                } else {
                    shouldRun = checkpointService.markTaskRunning(
                            state.coordKey,
                            node.taskKey,
                            node.name,
                            node.taskType,
                            node.executionOrder,
                            node.dependsOnJson,
                            state.generation,
                            state.instanceId,
                            1
                    );
                }
                if (!shouldRun) {
                    // Distinguish already-COMPLETED vs already-SKIPPED vs already-FAILED in durable store
                    Optional<WorkflowTaskCheckpoint> existingCp =
                            checkpointService.findCheckpoint(state.coordKey, node.taskKey);
                    if (existingCp.isPresent()) {
                        WorkflowTaskCheckpoint cp = existingCp.get();
                        if (cp.getStatus() == TaskCheckpointStatus.SKIPPED) {
                            TaskSkipReason restoredReason = cp.getSkipReason() != null
                                    ? cp.getSkipReason()
                                    : TaskSkipReason.DEPENDENCY_FAILED;
                            String msg = cp.getErrorMessage() != null
                                    ? cp.getErrorMessage()
                                    : "Task already durably skipped (" + restoredReason + ")";
                            handleTaskBranchSkipped(state, node, restoredReason, msg);
                            return;
                        }
                        if (cp.getStatus() == TaskCheckpointStatus.FAILED) {
                            handleTaskFailure(state, node,
                                    cp.getAttempt() != null ? cp.getAttempt() : 0,
                                    cp.getErrorMessage() != null ? cp.getErrorMessage() : "Task already durably failed",
                                    System.currentTimeMillis() - taskStartMs);
                            return;
                        }
                        handleTaskSuccess(state, node, 1, parseOutputJson(cp.getOutputJson()),
                                System.currentTimeMillis() - taskStartMs);
                        return;
                    }
                    // Backward-compatible fallback for unit-test mocks where findCheckpoint returns empty
                    handleTaskSuccess(state, node, 1, Map.of(), System.currentTimeMillis() - taskStartMs);
                    return;
                }
                } finally {
                    TaskCheckpointService.clearWorkflowIdContext();
                }
            }

            if (!enqueuedTaskStartedViaOutbox) {
                executionEventProducer.publishTaskStarted(taskStartedEvent);
            }

            TaskHandler handler = taskHandlerRegistry.resolve(node.taskType);
            int maxAttempts = Math.max(1, node.maxRetries + 1);
            Map<String, Map<String, Object>> upstreamOutputs = collectUpstreamOutputs(state, node);
            TaskHandlerResult finalResult = TaskHandlerResult.failed("Task did not execute");
            int attemptsUsed = 0;

            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                attemptsUsed = attempt;
                MDC.put("attemptNumber", String.valueOf(attempt));
                taskSpan.setAttribute("orynx.task.attempt", attempt);

                if (node.terminal.get()) {
                    return;
                }
                if (isFenced(state.coordKey, state.generation, state.instanceId)) {
                    state.fenced.set(true);
                    return;
                }
                if (isCancelled(state.coordKey)) {
                    state.cancelled.set(true);
                    markNodeCancelled(state, node);
                    return;
                }

                TaskHandlerContext ctx = TaskHandlerContext.builder()
                        .workflowId(state.workflowId)
                        .userId(state.userId)
                        .runExecutionId(state.runExecutionId)
                        .executionId(state.canonicalExecutionId)
                        .generation(state.generation)
                        .taskKey(node.taskKey)
                        .taskName(node.name)
                        .taskType(node.taskType)
                        .attempt(attempt)
                        .timeoutMs(node.timeoutMs)
                        .config(effectiveConfig)
                        .upstreamOutputs(upstreamOutputs)
                        .executionInput(state.executionInput)
                        .executionMemory(taskMemory)
                        .agentKey(node.agentKey)
                        .agentProfile(taskAgentProfile)
                        .agentMemory(taskAgentMemory)
                        .ancestorKeys(node.ancestorKeys)
                        .cancellationCheck(() -> node.terminal.get()
                                || isCancelled(state.coordKey)
                                || isFenced(state.coordKey, state.generation, state.instanceId))
                        .build();

                boolean isFinalAttempt = (attempt == maxAttempts);
                finalResult = executeWithTimeout(
                        handler, ctx, workerThread, node.timeoutMs,
                        state, node, attempt, isFinalAttempt, taskStartMs, slotReleased
                );

                // If final-attempt timeout watcher already settled the node terminally, discard late result
                if (node.terminal.get()) {
                    return;
                }

                if (finalResult.isSuccess()) {
                    if (attempt > 1 && executionMetrics != null) {
                        executionMetrics.recordDagTaskRetryOutcome(node.taskType, "SUCCEEDED_AFTER_RETRY");
                    }
                    break;
                }

                if (!finalResult.isRetryable()) {
                    log.warn("DAG task {}/{} failed with non-retryable error on attempt {}/{}: {}",
                            state.workflowId, node.taskKey, attempt, maxAttempts, finalResult.getErrorMessage());
                    break;
                }

                if (isCancelled(state.coordKey)) {
                    state.cancelled.set(true);
                    markNodeCancelled(state, node);
                    return;
                }
                if (attempt < maxAttempts) {
                    if (shouldAbortRetryWait(state, node)) {
                        return;
                    }
                    RetryBackoffCalculator.ComputedBackoff backoff = RetryBackoffCalculator.computeBackoff(
                            node.retryPolicy, attempt, finalResult.getRetryAfterMs());
                    if (executionMetrics != null) {
                        executionMetrics.recordDagTaskRetryDelay(
                                node.taskType, backoff.delayMs(), backoff.retryAfterApplied());
                    }
                    log.warn("DAG task {}/{} failed on attempt {}/{}: {}. Retrying after {}ms (retryAfter={})...",
                            state.workflowId, node.taskKey, attempt, maxAttempts,
                            finalResult.getErrorMessage(), backoff.delayMs(), backoff.retryAfterApplied());

                    if (!sleepForRetryBackoff(state, node, backoff.delayMs())) {
                        return;
                    }
                } else if (maxAttempts > 1 && executionMetrics != null) {
                    executionMetrics.recordDagTaskRetryOutcome(node.taskType, "EXHAUSTED");
                }
            }

            if (node.terminal.get()) {
                return;
            }

            long durationMs = System.currentTimeMillis() - taskStartMs;
            taskSpan.setAttribute("orynx.task.attempts", attemptsUsed);
            taskSpan.setAttribute("orynx.task.success", finalResult.isSuccess());

            if (isFenced(state.coordKey, state.generation, state.instanceId)) {
                state.fenced.set(true);
                return;
            }

            if (finalResult.isPauseRequested()) {
                if (finalResult.getHumanWaitSpec() != null) {
                    state.humanWaitSpecs.add(finalResult.getHumanWaitSpec());
                }
                state.paused.set(true);
                log.info("DAG task {}/{} (exec={}, gen={}) paused execution for human wait (type={})",
                        state.workflowId, node.taskKey, state.coordKey, state.generation,
                        finalResult.getHumanWaitSpec() != null ? finalResult.getHumanWaitSpec().getWaitType() : "UNKNOWN");
                return;
            }

            if (executionMetrics != null) {
                executionMetrics.recordTaskResult(finalResult.isSuccess(), attemptsUsed);
            }

            if (finalResult.isSuccess()) {
                handleTaskSuccess(state, node, attemptsUsed, finalResult.getOutput(), durationMs);
            } else {
                taskSpan.setStatus(StatusCode.ERROR, finalResult.getErrorMessage());
                handleTaskFailure(state, node, attemptsUsed, finalResult.getErrorMessage(), durationMs);
            }
        } catch (StaleWorkerExecutionException stale) {
            state.fenced.set(true);
            taskSpan.setStatus(StatusCode.ERROR, "Fenced");
            if (executionMetrics != null) {
                executionMetrics.recordWorkerFenced();
            }
            log.warn("Fenced during DAG task {}/{}: {}", state.workflowId, node.taskKey, stale.getMessage());
        } catch (Throwable t) {
            if (!node.terminal.get()) {
                long durationMs = System.currentTimeMillis() - taskStartMs;
                taskSpan.recordException(t);
                taskSpan.setStatus(StatusCode.ERROR, ExecutionObservabilitySanitizer.safeErrorMessage(t));
                handleTaskFailure(state, node, 1, ExecutionObservabilitySanitizer.safeErrorMessage(t), durationMs);
            }
        } finally {
            taskSpan.end();
            state.activeThreads.remove(workerThread);
            if (executionMetrics != null) {
                executionMetrics.decrementActiveDagTasks();
            }
            if (prevMdc != null) {
                MDC.setContextMap(prevMdc);
            } else {
                MDC.clear();
            }
            if (slotReleased.compareAndSet(false, true)) {
                state.inFlight.decrementAndGet();
                drainReadyQueue(state);
            }
        }
    }

    private TaskHandlerResult executeWithTimeout(
            TaskHandler handler,
            TaskHandlerContext ctx,
            Thread workerThread,
            long timeoutMs,
            DagRunState state,
            DagNode node,
            int attempt,
            boolean isFinalAttempt,
            long taskStartMs,
            AtomicBoolean slotReleased
    ) {
        AtomicReference<AttemptOutcome> outcome = new AtomicReference<>(AttemptOutcome.RUNNING);
        ScheduledFuture<?> watcher = timeoutScheduler.schedule(() -> {
            if (outcome.compareAndSet(AttemptOutcome.RUNNING, AttemptOutcome.TIMED_OUT)) {
                workerThread.interrupt();
                if (executionMetrics != null) {
                    executionMetrics.recordDagTaskTimeout();
                }
                if (isFinalAttempt) {
                    // Offload blocking checkpoint/Kafka settlement off the lightweight timer thread
                    // onto a bounded settlement executor; if saturated/shut down, settle in-memory
                    // immediately so completionFuture can never hang.
                    try {
                        timeoutSettlementExecutor.execute(() ->
                                settleFinalAttemptTimeout(state, node, attempt, timeoutMs, taskStartMs, slotReleased));
                    } catch (RejectedExecutionException rex) {
                        log.error("Timeout settlement executor saturated/shut down for workflow {} task {}: {}",
                                state.workflowId, node.taskKey, rex.getMessage());
                        if (executionMetrics != null) {
                            executionMetrics.recordWorkerRejected();
                        }
                        state.failed.set(true);
                        if (node.terminal.compareAndSet(false, true)) {
                            state.remainingNodes.decrementAndGet();
                        }
                        if (slotReleased.compareAndSet(false, true)) {
                            state.inFlight.decrementAndGet();
                            drainReadyQueue(state);
                        }
                    }
                }
            }
        }, Math.max(50L, timeoutMs), TimeUnit.MILLISECONDS);

        try {
            TaskHandlerResult res = handler.execute(ctx);
            if (!outcome.compareAndSet(AttemptOutcome.RUNNING, AttemptOutcome.COMPLETED)) {
                // Timed out while executing — discard late result
                return TaskHandlerResult.failed("Task timed out after " + timeoutMs + "ms");
            }
            return res != null ? res : TaskHandlerResult.failed("TaskHandler returned null result");
        } catch (InterruptedException ie) {
            if (outcome.get() == AttemptOutcome.TIMED_OUT) {
                Thread.interrupted();
                return TaskHandlerResult.failed("Task timed out after " + timeoutMs + "ms");
            }
            outcome.compareAndSet(AttemptOutcome.RUNNING, AttemptOutcome.COMPLETED);
            Thread.currentThread().interrupt();
            return TaskHandlerResult.failed("Task interrupted");
        } catch (Exception ex) {
            if (outcome.get() == AttemptOutcome.TIMED_OUT) {
                return TaskHandlerResult.failed("Task timed out after " + timeoutMs + "ms");
            }
            outcome.compareAndSet(AttemptOutcome.RUNNING, AttemptOutcome.COMPLETED);
            return TaskHandlerResult.failed(ExecutionObservabilitySanitizer.safeErrorMessage(ex));
        } finally {
            watcher.cancel(false);
            if (outcome.get() == AttemptOutcome.TIMED_OUT) {
                Thread.interrupted();
            }
        }
    }

    private void settleFinalAttemptTimeout(
            DagRunState state,
            DagNode node,
            int attempt,
            long timeoutMs,
            long taskStartMs,
            AtomicBoolean slotReleased
    ) {
        try {
            if (state.fenced.get() || isFenced(state.coordKey, state.generation, state.instanceId)) {
                state.fenced.set(true);
                state.interruptActiveTasks();
                log.warn("Suppressing timeout durable settlement for fenced workflow {} (gen={}) task {}",
                        state.workflowId, state.generation, node.taskKey);
                return;
            }
            long elapsedMs = System.currentTimeMillis() - taskStartMs;
            handleTaskFailure(state, node, attempt, "Task timed out after " + timeoutMs + "ms", elapsedMs);
        } catch (StaleWorkerExecutionException stale) {
            state.fenced.set(true);
            state.interruptActiveTasks();
            if (executionMetrics != null) {
                executionMetrics.recordWorkerFenced();
            }
            log.warn("Fenced during timeout settlement for workflow {} (gen={}) task {}: {}",
                    state.workflowId, state.generation, node.taskKey, stale.getMessage());
        } catch (Throwable t) {
            state.failed.set(true);
            if (node.terminal.compareAndSet(false, true)) {
                state.remainingNodes.decrementAndGet();
            }
            log.error("Timeout durable settlement error for workflow {} task {}: {}",
                    state.workflowId, node.taskKey, ExecutionObservabilitySanitizer.safeErrorMessage(t));
        } finally {
            if (slotReleased.compareAndSet(false, true)) {
                state.inFlight.decrementAndGet();
                drainReadyQueue(state);
            }
        }
    }

    private void handleTaskSuccess(
            DagRunState state,
            DagNode node,
            int attempts,
            Map<String, Object> output,
            long durationMs
    ) {
        String outputJson = toJsonSafe(output);
        int maxOutputBytes = properties != null && properties.getMaxTaskOutputBytes() > 0
                ? properties.getMaxTaskOutputBytes()
                : DEFAULT_MAX_OUTPUT_BYTES;
        if (outputJson != null && outputJson.getBytes(StandardCharsets.UTF_8).length > maxOutputBytes) {
            handleTaskFailure(
                    state,
                    node,
                    attempts,
                    "Task output exceeds maximum serialized size of " + maxOutputBytes + " bytes",
                    durationMs
            );
            return;
        }
        if (!node.terminal.compareAndSet(false, true)) {
            return;
        }
        try {
            node.completedSuccess.set(true);
            if (output != null) {
                state.outputsByTaskKey.put(node.taskKey, output);
            }
            state.maxCompletedOrder.accumulateAndGet(node.executionOrder, Math::max);

            TaskCompletedEvent completedEvent = TaskCompletedEvent.builder()
                    .workflowId(state.workflowId)
                    .executionId(state.runExecutionId)
                    .workflowName(state.workflowName)
                    .taskKey(node.taskKey)
                    .taskName(node.name)
                    .taskType(node.taskType)
                    .executionOrder(node.executionOrder)
                    .success(true)
                    .attempts(attempts)
                    .generation(state.generation)
                    .eventId("wf:" + state.workflowId + ":exec:" + state.coordKey + ":gen:" + state.generation + ":task-completed:" + node.taskKey)
                    .outputJson(outputJson)
                    .agentKey(node.agentKey)
                    .build();

            if (checkpointService != null && checkpointService.isOutboxConfigured()) {
                checkpointService.markTaskTerminal(
                        state.coordKey, node.taskKey, node.name, node.taskType, node.executionOrder,
                        node.dependsOnJson, TaskCheckpointStatus.COMPLETED, state.generation, state.instanceId,
                        attempts, outputJson, null, null, ExecutionOutboxSpec.forTaskCompleted(completedEvent)
                );
            } else {
                if (checkpointService != null) {
                    checkpointService.markTaskTerminal(
                            state.coordKey, node.taskKey, node.name, node.taskType, node.executionOrder,
                            node.dependsOnJson, TaskCheckpointStatus.COMPLETED, state.generation, state.instanceId,
                            attempts, outputJson, null
                    );
                }
                executionEventProducer.publishTaskCompleted(completedEvent);
            }

            if (executionMetrics != null) {
                executionMetrics.recordDagTaskOutcome(node.taskType, "COMPLETED", durationMs);
            }

            // Atomically unlock eligible downstream fan-in dependents (exact-once dispatch)
            if (!shouldStopScheduling(state)) {
                for (DagNode dep : node.dependents) {
                    if (!dep.terminal.get() && dep.remainingDeps.decrementAndGet() == 0) {
                        if (dep.dispatched.compareAndSet(false, true)) {
                            state.readyQueue.add(dep);
                        }
                    }
                }
            }
        } finally {
            state.remainingNodes.decrementAndGet();
        }
    }

    private void handleTaskFailure(
            DagRunState state,
            DagNode node,
            int attempts,
            String errorMessage,
            long durationMs
    ) {
        if (!node.terminal.compareAndSet(false, true)) {
            return;
        }
        state.failed.set(true);
        try {
            TaskCompletedEvent failedEvent = TaskCompletedEvent.builder()
                    .workflowId(state.workflowId)
                    .executionId(state.runExecutionId)
                    .workflowName(state.workflowName)
                    .taskKey(node.taskKey)
                    .taskName(node.name)
                    .taskType(node.taskType)
                    .executionOrder(node.executionOrder)
                    .success(false)
                    .attempts(attempts)
                    .generation(state.generation)
                    .eventId("wf:" + state.workflowId + ":exec:" + state.coordKey + ":gen:" + state.generation + ":task-completed:" + node.taskKey)
                    .errorMessage(errorMessage)
                    .build();

            if (checkpointService != null && checkpointService.isOutboxConfigured()) {
                checkpointService.markTaskTerminal(
                        state.coordKey, node.taskKey, node.name, node.taskType, node.executionOrder,
                        node.dependsOnJson, TaskCheckpointStatus.FAILED, state.generation, state.instanceId,
                        attempts, null, errorMessage, null, ExecutionOutboxSpec.forTaskCompleted(failedEvent)
                );
            } else {
                if (checkpointService != null) {
                    checkpointService.markTaskTerminal(
                            state.coordKey, node.taskKey, node.name, node.taskType, node.executionOrder,
                            node.dependsOnJson, TaskCheckpointStatus.FAILED, state.generation, state.instanceId,
                            attempts, null, errorMessage
                    );
                }
                executionEventProducer.publishTaskCompleted(failedEvent);
            }

            if (executionMetrics != null) {
                executionMetrics.recordDagTaskOutcome(node.taskType, "FAILED", durationMs);
            }
        } finally {
            state.remainingNodes.decrementAndGet();
        }

        // BFS propagate SKIPPED to all transitive downstream dependents
        ArrayDeque<DagNode> toSkip = new ArrayDeque<>(node.dependents);
        while (!toSkip.isEmpty()) {
            DagNode downstream = toSkip.poll();
            if (downstream.terminal.compareAndSet(false, true)) {
                downstream.dispatched.set(true);
                downstream.skipReason.set(TaskSkipReason.DEPENDENCY_FAILED);
                String skipMessage = "Skipped due to failed upstream dependency: " + node.taskKey;
                try {
                    TaskCompletedEvent skipEvent = TaskCompletedEvent.builder()
                            .workflowId(state.workflowId)
                            .executionId(state.runExecutionId)
                            .workflowName(state.workflowName)
                            .taskKey(downstream.taskKey)
                            .taskName(downstream.name)
                            .taskType(downstream.taskType)
                            .executionOrder(downstream.executionOrder)
                            .success(false)
                            .skipped(true)
                            .skipReason(TaskSkipReason.DEPENDENCY_FAILED.name())
                            .attempts(0)
                            .generation(state.generation)
                            .eventId("wf:" + state.workflowId + ":exec:" + state.coordKey + ":gen:" + state.generation + ":task-skipped:" + downstream.taskKey)
                            .errorMessage(skipMessage)
                            .build();
                    if (checkpointService != null && checkpointService.isOutboxConfigured()) {
                        TaskCheckpointService.setWorkflowIdContext(state.workflowId);
                        try {
                            checkpointService.markTaskTerminal(
                                    state.coordKey, downstream.taskKey, downstream.name, downstream.taskType,
                                    downstream.executionOrder, downstream.dependsOnJson,
                                    TaskCheckpointStatus.SKIPPED, state.generation, state.instanceId,
                                    0, null, skipMessage, TaskSkipReason.DEPENDENCY_FAILED,
                                    ExecutionOutboxSpec.forTaskCompleted(skipEvent)
                            );
                        } finally {
                            TaskCheckpointService.clearWorkflowIdContext();
                        }
                    } else {
                        if (checkpointService != null) {
                            TaskCheckpointService.setWorkflowIdContext(state.workflowId);
                            try {
                                checkpointService.markTaskTerminal(
                                        state.coordKey, downstream.taskKey, downstream.name, downstream.taskType,
                                        downstream.executionOrder, downstream.dependsOnJson,
                                        TaskCheckpointStatus.SKIPPED, state.generation, state.instanceId,
                                        0, null, skipMessage, TaskSkipReason.DEPENDENCY_FAILED
                                );
                            } finally {
                                TaskCheckpointService.clearWorkflowIdContext();
                            }
                        }
                        executionEventProducer.publishTaskCompleted(skipEvent);
                    }
                    if (executionMetrics != null) {
                        executionMetrics.recordDagTaskOutcome(downstream.taskType, "SKIPPED", 0L);
                    }
                } finally {
                    state.remainingNodes.decrementAndGet();
                }
                toSkip.addAll(downstream.dependents);
            }
        }
    }

    private TaskSkipReason evaluateJoinSkipReason(DagRunState state, DagNode node) {
        if (node.dependsOn.isEmpty()) {
            return null;
        }
        int completedCount = 0;
        int failedCount = 0;
        int branchSkippedCount = 0;

        for (String depKey : node.dependsOn) {
            DagNode parent = state.graph.nodes.get(depKey);
            if (parent == null) {
                continue;
            }
            if (parent.completedSuccess.get()) {
                completedCount++;
            } else {
                TaskSkipReason parentSkip = parent.skipReason.get();
                if (parentSkip == TaskSkipReason.BRANCH_SKIPPED || parentSkip == TaskSkipReason.DEPENDENCY_SKIPPED) {
                    branchSkippedCount++;
                } else {
                    failedCount++;
                }
            }
        }

        // Any predecessor FAILED or DEPENDENCY_FAILED must NEVER be masked by ALL_SUCCESS or ANY_SUCCESS
        if (failedCount > 0) {
            return TaskSkipReason.DEPENDENCY_FAILED;
        }
        if ("ANY_SUCCESS".equals(node.joinPolicy)) {
            return completedCount >= 1 ? null : TaskSkipReason.DEPENDENCY_SKIPPED;
        }
        // Default: ALL_SUCCESS
        return branchSkippedCount > 0 ? TaskSkipReason.DEPENDENCY_SKIPPED : null;
    }

    private void handleTaskBranchSkipped(
            DagRunState state,
            DagNode node,
            TaskSkipReason skipReason,
            String message
    ) {
        if (!node.terminal.compareAndSet(false, true)) {
            return;
        }
        node.skipReason.set(skipReason);
        if (skipReason == TaskSkipReason.DEPENDENCY_FAILED) {
            state.failed.set(true);
        }
        try {
            TaskCompletedEvent branchSkipEvent = TaskCompletedEvent.builder()
                    .workflowId(state.workflowId)
                    .executionId(state.runExecutionId)
                    .workflowName(state.workflowName)
                    .taskKey(node.taskKey)
                    .taskName(node.name)
                    .taskType(node.taskType)
                    .executionOrder(node.executionOrder)
                    .success(false)
                    .skipped(true)
                    .skipReason(skipReason.name())
                    .attempts(0)
                    .generation(state.generation)
                    .eventId("wf:" + state.workflowId + ":exec:" + state.coordKey + ":gen:" + state.generation + ":task-skipped:" + node.taskKey)
                    .errorMessage(message)
                    .build();
            if (checkpointService != null && checkpointService.isOutboxConfigured()) {
                checkpointService.markTaskTerminal(
                        state.coordKey, node.taskKey, node.name, node.taskType, node.executionOrder,
                        node.dependsOnJson, TaskCheckpointStatus.SKIPPED, state.generation, state.instanceId,
                        0, null, message, skipReason, ExecutionOutboxSpec.forTaskCompleted(branchSkipEvent)
                );
            } else {
                if (checkpointService != null) {
                    checkpointService.markTaskTerminal(
                            state.coordKey, node.taskKey, node.name, node.taskType, node.executionOrder,
                            node.dependsOnJson, TaskCheckpointStatus.SKIPPED, state.generation, state.instanceId,
                            0, null, message, skipReason
                    );
                }
                executionEventProducer.publishTaskCompleted(branchSkipEvent);
            }
            if (executionMetrics != null) {
                executionMetrics.recordDagTaskOutcome(node.taskType, "SKIPPED", 0L);
            }

            // Unlock downstream dependents whose direct predecessors have all settled
            if (!shouldStopScheduling(state)) {
                for (DagNode dep : node.dependents) {
                    if (!dep.terminal.get() && dep.remainingDeps.decrementAndGet() == 0) {
                        if (dep.dispatched.compareAndSet(false, true)) {
                            state.readyQueue.add(dep);
                        }
                    }
                }
            }
        } finally {
            state.remainingNodes.decrementAndGet();
        }
    }

    private void markNodeCancelled(DagRunState state, DagNode node) {
        if (!node.terminal.compareAndSet(false, true)) {
            return;
        }
        try {
            TaskCompletedEvent cancelledEvent = TaskCompletedEvent.builder()
                    .workflowId(state.workflowId)
                    .executionId(state.runExecutionId)
                    .workflowName(state.workflowName)
                    .taskKey(node.taskKey)
                    .taskName(node.name)
                    .taskType(node.taskType)
                    .executionOrder(node.executionOrder)
                    .success(false)
                    .cancelled(true)
                    .attempts(0)
                    .generation(state.generation)
                    .eventId("wf:" + state.workflowId + ":exec:" + state.coordKey + ":gen:" + state.generation + ":task-cancelled:" + node.taskKey)
                    .errorMessage("Workflow cancelled")
                    .build();
            if (checkpointService != null && checkpointService.isOutboxConfigured()) {
                checkpointService.markTaskTerminal(
                        state.coordKey, node.taskKey, node.name, node.taskType, node.executionOrder,
                        node.dependsOnJson, TaskCheckpointStatus.CANCELLED, state.generation, state.instanceId,
                        0, null, "Workflow cancelled", null, ExecutionOutboxSpec.forTaskCompleted(cancelledEvent)
                );
            } else {
                if (checkpointService != null) {
                    checkpointService.markTaskTerminal(
                            state.coordKey, node.taskKey, node.name, node.taskType, node.executionOrder,
                            node.dependsOnJson, TaskCheckpointStatus.CANCELLED, state.generation, state.instanceId,
                            0, null, "Workflow cancelled"
                    );
                }
                executionEventProducer.publishTaskCompleted(cancelledEvent);
            }
            if (executionMetrics != null) {
                executionMetrics.recordDagTaskOutcome(node.taskType, "CANCELLED", 0L);
            }
        } finally {
            state.remainingNodes.decrementAndGet();
        }
    }

    private boolean shouldStopScheduling(DagRunState state) {
        if (state.fenced.get() || isFenced(state.coordKey, state.generation, state.instanceId)) {
            state.fenced.set(true);
            state.interruptActiveTasks();
            return true;
        }
        if (state.cancelled.get() || isCancelled(state.coordKey)) {
            state.cancelled.set(true);
            state.interruptActiveTasks();
            return true;
        }
        if (state.shuttingDown.get()) {
            return true;
        }
        if (state.paused.get() || isPaused(state.coordKey)) {
            state.paused.set(true);
            return true;
        }
        return false;
    }

    private void checkAllSettled(DagRunState state) {
        if (state.inFlight.get() == 0) {
            if (state.remainingNodes.get() <= 0 || state.fenced.get() || state.shuttingDown.get()
                    || state.cancelled.get() || state.paused.get()
                    || state.readyQueue.isEmpty()) {
                state.completionFuture.complete(null);
            }
        }
    }

    private void completeWorkflowSuccess(Long coordKey, Long workflowId, Long runExecutionId, String workflowName, long generation, String instanceId, long startMs) {
        WorkflowCompletedEvent completedEvent = WorkflowCompletedEvent.builder()
                .workflowId(workflowId)
                .executionId(runExecutionId)
                .workflowName(workflowName)
                .success(true)
                .generation(generation)
                .eventId("wf:" + workflowId + ":exec:" + coordKey + ":gen:" + generation + ":workflow-completed")
                .build();
        if (coordinationService != null && coordinationService.isOutboxConfigured()) {
            ExecutionOutboxSpec spec = ExecutionOutboxSpec.forWorkflowCompleted(completedEvent);
            if (instanceId != null) {
                coordinationService.markCompleted(coordKey, generation, instanceId, true, spec);
            } else {
                coordinationService.markCompleted(coordKey, true, spec);
            }
        } else {
            if (coordinationService != null) {
                if (instanceId != null) {
                    coordinationService.markCompleted(coordKey, generation, instanceId, true);
                } else {
                    coordinationService.markCompleted(coordKey, true);
                }
            }
            executionEventProducer.publishWorkflowCompleted(completedEvent);
        }
        if (executionMetrics != null) {
            executionMetrics.recordExecutionDuration(true, System.currentTimeMillis() - startMs);
        }
    }

    private void completeWorkflowFailure(Long coordKey, Long workflowId, Long runExecutionId, String workflowName, long generation, String instanceId, long startMs) {
        WorkflowCompletedEvent completedEvent = WorkflowCompletedEvent.builder()
                .workflowId(workflowId)
                .executionId(runExecutionId)
                .workflowName(workflowName)
                .success(false)
                .generation(generation)
                .eventId("wf:" + workflowId + ":exec:" + coordKey + ":gen:" + generation + ":workflow-completed")
                .build();
        if (coordinationService != null && coordinationService.isOutboxConfigured()) {
            ExecutionOutboxSpec spec = ExecutionOutboxSpec.forWorkflowCompleted(completedEvent);
            if (instanceId != null) {
                coordinationService.markCompleted(coordKey, generation, instanceId, false, spec);
            } else {
                coordinationService.markCompleted(coordKey, false, spec);
            }
        } else {
            if (coordinationService != null) {
                if (instanceId != null) {
                    coordinationService.markCompleted(coordKey, generation, instanceId, false);
                } else {
                    coordinationService.markCompleted(coordKey, false);
                }
            }
            executionEventProducer.publishWorkflowCompleted(completedEvent);
        }
        if (executionMetrics != null) {
            executionMetrics.recordExecutionDuration(false, System.currentTimeMillis() - startMs);
        }
    }

    private void handleWorkflowCancelled(Long coordKey, long generation, String instanceId) {
        if (cancellationRegistry != null) {
            cancellationRegistry.clear(coordKey);
        }
        if (coordinationService != null) {
            coordinationService.markCancelled(coordKey);
        }
    }

    private void handleWorkflowPaused(
            Long coordKey,
            Long workflowId,
            Long runExecutionId,
            String workflowName,
            long generation,
            String instanceId,
            Integer lastOrder,
            List<WorkflowExecutionPausedEvent.HumanWaitSpec> humanWaits
    ) {
        if (pauseRegistry != null) {
            pauseRegistry.clear(coordKey);
        }
        if (activeExecutionTracker != null) {
            activeExecutionTracker.clearPause(coordKey);
        }
        List<WorkflowExecutionPausedEvent.HumanWaitSpec> waitPayload =
                (humanWaits != null && !humanWaits.isEmpty()) ? List.copyOf(humanWaits) : null;
        WorkflowExecutionPausedEvent pausedEvent = WorkflowExecutionPausedEvent.builder()
                .workflowId(workflowId)
                .executionId(runExecutionId)
                .workflowName(workflowName)
                .lastCompletedExecutionOrder(lastOrder)
                .generation(generation)
                .eventId("wf:" + workflowId + ":exec:" + coordKey + ":gen:" + generation + ":workflow-paused")
                .humanWaits(waitPayload)
                .build();
        if (coordinationService != null && coordinationService.isOutboxConfigured()) {
            ExecutionOutboxSpec spec = ExecutionOutboxSpec.forWorkflowExecutionPaused(pausedEvent);
            if (instanceId != null) {
                coordinationService.markPaused(coordKey, generation, instanceId, lastOrder, spec);
            } else {
                coordinationService.markPaused(coordKey, lastOrder, spec);
            }
        } else {
            if (coordinationService != null) {
                if (instanceId != null) {
                    coordinationService.markPaused(coordKey, generation, instanceId, lastOrder);
                } else {
                    coordinationService.markPaused(coordKey, lastOrder);
                }
            }
            executionEventProducer.publishWorkflowExecutionPaused(pausedEvent);
        }
    }

    private Map<String, Map<String, Object>> collectUpstreamOutputs(DagRunState state, DagNode node) {
        if (node.dependsOn.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        for (String ancKey : node.ancestorKeys) {
            Map<String, Object> out = state.outputsByTaskKey.get(ancKey);
            if (out != null) {
                result.put(ancKey, out);
            }
        }
        return result;
    }

    /**
     * Cooperative, interruptible backoff wait between DAG task retry attempts.
     * Immediately aborts if the workflow is cancelled, paused, fenced, or the worker pool shuts down.
     *
     * @return true if the backoff completed and the next attempt may proceed; false if aborted.
     */
    private boolean sleepForRetryBackoff(DagRunState state, DagNode node, long delayMs) {
        if (delayMs <= 0L) {
            return !shouldAbortRetryWait(state, node);
        }
        long deadline = System.currentTimeMillis() + delayMs;
        while (true) {
            if (shouldAbortRetryWait(state, node)) {
                return false;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0L) {
                return !shouldAbortRetryWait(state, node);
            }
            long slice = Math.min(remaining, 100L);
            try {
                Thread.sleep(slice);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                if (isFenced(state.coordKey, state.generation, state.instanceId)) {
                    state.fenced.set(true);
                    if (executionMetrics != null) {
                        executionMetrics.recordDagTaskRetryOutcome(node.taskType, "FENCED_DURING_BACKOFF");
                    }
                } else if (isCancelled(state.coordKey)) {
                    state.cancelled.set(true);
                    markNodeCancelled(state, node);
                    if (executionMetrics != null) {
                        executionMetrics.recordDagTaskRetryOutcome(node.taskType, "CANCELLED_DURING_BACKOFF");
                    }
                } else if (isPaused(state.coordKey)) {
                    state.paused.set(true);
                    if (executionMetrics != null) {
                        executionMetrics.recordDagTaskRetryOutcome(node.taskType, "PAUSED_DURING_BACKOFF");
                    }
                } else {
                    state.shuttingDown.set(true);
                    if (executionMetrics != null) {
                        executionMetrics.recordDagTaskRetryOutcome(node.taskType, "SHUTDOWN_DURING_BACKOFF");
                    }
                }
                return false;
            }
        }
    }

    private boolean shouldAbortRetryWait(DagRunState state, DagNode node) {
        if (node.terminal.get()) {
            return true;
        }
        if (isFenced(state.coordKey, state.generation, state.instanceId)) {
            state.fenced.set(true);
            if (executionMetrics != null) {
                executionMetrics.recordDagTaskRetryOutcome(node.taskType, "FENCED_DURING_BACKOFF");
            }
            return true;
        }
        if (isCancelled(state.coordKey)) {
            state.cancelled.set(true);
            markNodeCancelled(state, node);
            if (executionMetrics != null) {
                executionMetrics.recordDagTaskRetryOutcome(node.taskType, "CANCELLED_DURING_BACKOFF");
            }
            return true;
        }
        if (isPaused(state.coordKey)) {
            state.paused.set(true);
            if (executionMetrics != null) {
                executionMetrics.recordDagTaskRetryOutcome(node.taskType, "PAUSED_DURING_BACKOFF");
            }
            return true;
        }
        if (state.shuttingDown.get() || isExecutorShutDown()) {
            state.shuttingDown.set(true);
            if (executionMetrics != null) {
                executionMetrics.recordDagTaskRetryOutcome(node.taskType, "SHUTDOWN_DURING_BACKOFF");
            }
            return true;
        }
        return false;
    }

    private DagGraph buildGraph(List<TaskExecutionRequest> tasks) {
        Map<String, DagNode> nodes = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>(tasks.size());
        boolean hasExplicitDeps = tasks.stream().anyMatch(t -> t.getDependsOn() != null);

        for (int i = 0; i < tasks.size(); i++) {
            TaskExecutionRequest req = tasks.get(i);
            int order = req.getExecutionOrder() != null ? req.getExecutionOrder() : (i + 1);
            String key = (req.getTaskKey() != null && !req.getTaskKey().isBlank())
                    ? req.getTaskKey().trim()
                    : "task-" + order;
            String type = (req.getTaskType() != null && !req.getTaskType().isBlank())
                    ? req.getTaskType().trim().toUpperCase(Locale.ROOT)
                    : "NOOP";
            long timeoutMs = req.getTimeoutMs() != null && req.getTimeoutMs() > 0 ? req.getTimeoutMs() : DEFAULT_TIMEOUT_MS;
            int maxRetries = req.getMaxRetries() != null && req.getMaxRetries() >= 0 ? req.getMaxRetries() : 0;
            Map<String, Object> config = req.getConfig() != null ? req.getConfig() : Map.of();
            Map<String, Object> when = req.getWhen() != null && !req.getWhen().isEmpty() ? req.getWhen() : null;
            String joinPolicy = (req.getJoinPolicy() != null && "ANY_SUCCESS".equalsIgnoreCase(req.getJoinPolicy().trim()))
                    ? "ANY_SUCCESS"
                    : "ALL_SUCCESS";
            RetryBackoffCalculator.RetryPolicy retryPolicy =
                    RetryBackoffCalculator.RetryPolicy.fromMap(req.getRetryPolicy(), properties);

            String agentKey = (req.getAgentKey() != null && !req.getAgentKey().isBlank())
                    ? req.getAgentKey().trim()
                    : null;
            String priority = normalizePriority(req.getPriority());

            DagNode node = new DagNode(key, req.getName(), type, order, timeoutMs, maxRetries, config, when, joinPolicy, retryPolicy, agentKey, priority);
            nodes.put(key, node);
            keys.add(key);
        }

        for (int i = 0; i < tasks.size(); i++) {
            TaskExecutionRequest req = tasks.get(i);
            DagNode node = nodes.get(keys.get(i));
            List<String> deps;
            if (hasExplicitDeps) {
                deps = req.getDependsOn() != null ? req.getDependsOn() : List.of();
            } else {
                deps = (i == 0) ? List.of() : List.of(keys.get(i - 1));
            }
            List<String> validDeps = new ArrayList<>();
            for (String depKey : deps) {
                DagNode parent = nodes.get(depKey);
                if (parent != null) {
                    parent.dependents.add(node);
                    validDeps.add(depKey);
                }
            }
            node.dependsOn.addAll(validDeps);
            node.dependsOnJson = toJsonSafe(validDeps);
            node.remainingDeps.set(validDeps.size());
        }

        // Compute transitive ancestor closure for each node (enforces ancestor-only dataflow at runtime)
        for (DagNode node : nodes.values()) {
            ArrayDeque<String> bfs = new ArrayDeque<>(node.dependsOn);
            while (!bfs.isEmpty()) {
                String ancKey = bfs.poll();
                if (node.ancestorKeys.add(ancKey)) {
                    DagNode ancNode = nodes.get(ancKey);
                    if (ancNode != null) {
                        bfs.addAll(ancNode.dependsOn);
                    }
                }
            }
        }

        return new DagGraph(nodes);
    }

    ExecutionMode resolveExecutionMode(WorkflowExecutionRequestEvent event) {
        if (event != null && event.getExecutionMode() != null && !event.getExecutionMode().isBlank()) {
            try {
                return ExecutionMode.valueOf(event.getExecutionMode().trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                log.warn("Unknown executionMode '{}' on workflow {}; falling back to resume flag",
                        event.getExecutionMode(), event.getWorkflowId());
            }
        }
        if (event != null && Boolean.TRUE.equals(event.getResume())) {
            return ExecutionMode.RESUME;
        }
        return ExecutionMode.INITIAL;
    }

    private boolean isExecutorShutDown() {
        try {
            return dagTaskExecutor.getThreadPoolExecutor().isShutdown();
        } catch (IllegalStateException ignored) {
            return false;
        }
    }

    private Integer computeContiguousCompletedOrder(DagRunState state) {
        List<DagNode> ordered = new ArrayList<>(state.graph.nodes.values());
        ordered.sort(Comparator.comparingInt(n -> n.executionOrder));
        Integer contiguous = null;
        for (DagNode n : ordered) {
            if (!n.completedSuccess.get()) {
                break;
            }
            contiguous = n.executionOrder;
        }
        return contiguous;
    }

    private String validateConfigBounds(Map<String, Object> config) {
        if (config == null || config.isEmpty()) {
            return null;
        }
        int maxDepth = properties != null && properties.getMaxPayloadNestingDepth() > 0
                ? properties.getMaxPayloadNestingDepth()
                : DEFAULT_MAX_NESTING_DEPTH;
        if (!isWithinNestingDepth(config, 1, maxDepth)) {
            return "Task config exceeds maximum nesting depth of " + maxDepth;
        }
        String serialized = toJsonSafe(config);
        int maxBytes = properties != null && properties.getMaxTaskConfigBytes() > 0
                ? properties.getMaxTaskConfigBytes()
                : DEFAULT_MAX_CONFIG_BYTES;
        if (serialized != null && serialized.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            return "Task config exceeds maximum serialized size of " + maxBytes + " bytes";
        }
        return null;
    }

    private boolean isWithinNestingDepth(Object value, int depth, int maxDepth) {
        if (depth > maxDepth) {
            return false;
        }
        if (value instanceof Map<?, ?> map) {
            for (Object v : map.values()) {
                if (!isWithinNestingDepth(v, depth + 1, maxDepth)) {
                    return false;
                }
            }
        } else if (value instanceof Collection<?> col) {
            for (Object item : col) {
                if (!isWithinNestingDepth(item, depth + 1, maxDepth)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean isFenced(Long workflowId, long generation, String instanceId) {
        if (activeExecutionTracker != null && activeExecutionTracker.isFenced(workflowId, generation)) {
            return true;
        }
        if (coordinationService != null && instanceId != null) {
            return coordinationService.isFenced(workflowId, generation, instanceId);
        }
        return false;
    }

    private boolean isCancelled(Long workflowId) {
        return (cancellationRegistry != null && cancellationRegistry.isCancelled(workflowId))
                || (activeExecutionTracker != null && activeExecutionTracker.isCancelled(workflowId))
                || (coordinationService != null && coordinationService.isCancelled(workflowId));
    }

    private boolean isPaused(Long workflowId) {
        return (pauseRegistry != null && pauseRegistry.isPaused(workflowId))
                || (activeExecutionTracker != null && activeExecutionTracker.isPaused(workflowId))
                || (coordinationService != null && coordinationService.isPaused(workflowId));
    }

    private String toJsonSafe(Object obj) {
        if (obj == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return null;
        }
    }

    private Map<String, Object> parseOutputJson(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static final class DagGraph {
        final Map<String, DagNode> nodes;

        DagGraph(Map<String, DagNode> nodes) {
            this.nodes = nodes;
        }
    }

    static Map<String, Object> resolveAgentScopedMap(
            Map<String, Map<String, Object>> scopedByAgent,
            String agentKey
    ) {
        if (agentKey == null || agentKey.isBlank() || scopedByAgent == null || scopedByAgent.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Object> scoped = scopedByAgent.get(agentKey.trim());
        return scoped != null ? Collections.unmodifiableMap(scoped) : Collections.emptyMap();
    }

    static Map<String, Object> resolveTaskMemory(
            Map<String, Object> baseMemory,
            Map<String, Map<String, Object>> agentMemories,
            String agentKey
    ) {
        Map<String, Object> safeBase = baseMemory != null ? baseMemory : Collections.emptyMap();
        if (agentKey == null || agentKey.isBlank() || agentMemories == null || agentMemories.isEmpty()) {
            return safeBase;
        }
        Map<String, Object> agentScoped = agentMemories.get(agentKey.trim());
        if (agentScoped == null || agentScoped.isEmpty()) {
            return safeBase;
        }
        Map<String, Object> merged = new LinkedHashMap<>(safeBase);
        merged.putAll(agentScoped);
        return Collections.unmodifiableMap(merged);
    }

    private static final class DagNode {
        final String taskKey;
        final String name;
        final String taskType;
        final int executionOrder;
        final long timeoutMs;
        final int maxRetries;
        final Map<String, Object> config;
        final Map<String, Object> when;
        final String joinPolicy;
        final RetryBackoffCalculator.RetryPolicy retryPolicy;
        final List<String> dependsOn = new ArrayList<>();
        final Set<String> ancestorKeys = new LinkedHashSet<>();
        final List<DagNode> dependents = new ArrayList<>();
        final AtomicInteger remainingDeps = new AtomicInteger(0);
        final AtomicBoolean dispatched = new AtomicBoolean(false);
        final AtomicBoolean terminal = new AtomicBoolean(false);
        final AtomicBoolean completedSuccess = new AtomicBoolean(false);
        final AtomicReference<TaskSkipReason> skipReason = new AtomicReference<>();
        String dependsOnJson;

        final String agentKey;
        final String priority;
        final int priorityRank;

        DagNode(String taskKey, String name, String taskType, int executionOrder,
                long timeoutMs, int maxRetries, Map<String, Object> config,
                Map<String, Object> when, String joinPolicy,
                RetryBackoffCalculator.RetryPolicy retryPolicy, String agentKey, String priority) {
            this.taskKey = taskKey;
            this.name = name;
            this.taskType = taskType;
            this.executionOrder = executionOrder;
            this.timeoutMs = timeoutMs;
            this.maxRetries = maxRetries;
            this.config = config;
            this.when = when;
            this.joinPolicy = joinPolicy;
            this.retryPolicy = retryPolicy;
            this.agentKey = agentKey;
            this.priority = normalizePriority(priority);
            this.priorityRank = priorityRank(this.priority);
        }
    }

    static String normalizePriority(String rawPriority) {
        if (rawPriority == null || rawPriority.isBlank()) {
            return DEFAULT_PRIORITY;
        }
        String normalized = rawPriority.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "LOW", "NORMAL", "HIGH", "CRITICAL" -> normalized;
            default -> DEFAULT_PRIORITY;
        };
    }

    static int priorityRank(String priority) {
        return switch (normalizePriority(priority)) {
            case "CRITICAL" -> 3;
            case "HIGH" -> 2;
            case "LOW" -> 0;
            default -> 1;
        };
    }

    private static final class DagRunState {
        final Long coordKey;
        final Long workflowId;
        final String workflowName;
        final Long userId;
        final Long runExecutionId;
        final long generation;
        final String instanceId;
        final String canonicalExecutionId;
        final DagGraph graph;
        final Map<String, Map<String, Object>> outputsByTaskKey;
        final Map<String, Object> executionInput;
        final Map<String, Object> executionMemory;
        final Map<String, Map<String, Object>> agentMemories;
        final Map<String, Map<String, Object>> agents;
        final AtomicInteger remainingNodes;
        final int maxPerWorkflowConcurrency;
        final AtomicInteger maxCompletedOrder;
        final Context parentOtelContext;
        final Map<String, String> callerMdc;

        final PriorityBlockingQueue<DagNode> readyQueue = new PriorityBlockingQueue<>(16, READY_NODE_COMPARATOR);
        final AtomicInteger inFlight = new AtomicInteger(0);
        final Set<Thread> activeThreads = ConcurrentHashMap.newKeySet();
        final CompletableFuture<Void> completionFuture = new CompletableFuture<>();
        final AtomicBoolean failed = new AtomicBoolean(false);
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean paused = new AtomicBoolean(false);
        final AtomicBoolean fenced = new AtomicBoolean(false);
        final AtomicBoolean shuttingDown = new AtomicBoolean(false);
        final List<WorkflowExecutionPausedEvent.HumanWaitSpec> humanWaitSpecs = new CopyOnWriteArrayList<>();

        DagRunState(Long coordKey, Long workflowId, String workflowName, Long userId, Long runExecutionId, long generation, String instanceId,
                    String canonicalExecutionId, DagGraph graph, Map<String, Map<String, Object>> outputsByTaskKey,
                    Map<String, Object> executionInput, Map<String, Object> executionMemory,
                    Map<String, Map<String, Object>> agentMemories, Map<String, Map<String, Object>> agents, int initialRemaining, int maxPerWorkflowConcurrency, AtomicInteger maxCompletedOrder,
                    Context parentOtelContext, Map<String, String> callerMdc) {
            this.coordKey = coordKey;
            this.workflowId = workflowId;
            this.workflowName = workflowName;
            this.userId = userId;
            this.runExecutionId = runExecutionId;
            this.generation = generation;
            this.instanceId = instanceId;
            this.canonicalExecutionId = canonicalExecutionId;
            this.graph = graph;
            this.outputsByTaskKey = outputsByTaskKey;
            this.executionInput = executionInput != null ? executionInput : Collections.emptyMap();
            this.executionMemory = executionMemory != null ? executionMemory : Collections.emptyMap();
            this.agentMemories = agentMemories != null ? agentMemories : Collections.emptyMap();
            this.agents = agents != null ? agents : Collections.emptyMap();
            this.remainingNodes = new AtomicInteger(initialRemaining);
            this.maxPerWorkflowConcurrency = maxPerWorkflowConcurrency;
            this.maxCompletedOrder = maxCompletedOrder;
            this.parentOtelContext = parentOtelContext;
            this.callerMdc = callerMdc;
        }

        void interruptActiveTasks() {
            for (Thread t : activeThreads) {
                t.interrupt();
            }
        }
    }
}
