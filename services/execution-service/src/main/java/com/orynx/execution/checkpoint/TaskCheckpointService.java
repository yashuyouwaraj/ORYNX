package com.orynx.execution.checkpoint;

import com.orynx.execution.coordination.StaleWorkerExecutionException;
import com.orynx.execution.observability.ExecutionMetrics;
import com.orynx.execution.observability.ExecutionObservabilitySanitizer;
import com.orynx.execution.outbox.ExecutionOutboxSpec;
import com.orynx.execution.outbox.ExecutionOutboxWriter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Durable, transactional, generation-fenced task checkpoint service.
 * Guarantees:
 * - A stale execution generation can never overwrite a newer generation's task checkpoint.
 * - A COMPLETED checkpoint is never regressed or overwritten by stale/duplicate attempts.
 * - First-insert races on uk_wf_task_checkpoint (workflow_id, task_key) are resolved safely
 *   via bounded REQUIRES_NEW retry followed by PESSIMISTIC_WRITE row locking and generation check.
 * - Crash recovery reconstructs completed task outputs and skips already-completed tasks.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TaskCheckpointService {

    public static final int MAX_INSERT_RACE_ATTEMPTS = 3;
    public static final int MAX_CHECKPOINT_OUTPUT_BYTES = 32_768;

    private final WorkflowTaskCheckpointRepository repository;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private ExecutionMetrics executionMetrics;

    @Autowired(required = false)
    private ExecutionOutboxWriter outboxWriter;

    public boolean isOutboxConfigured() {
        return outboxWriter != null;
    }

    public boolean isOutboxWriteEnabled() {
        return outboxWriter != null && outboxWriter.isWriteEnabled();
    }

    private static final ThreadLocal<Long> WORKFLOW_ID_CONTEXT = new ThreadLocal<>();

    public static void setWorkflowIdContext(Long workflowId) {
        if (workflowId != null) {
            WORKFLOW_ID_CONTEXT.set(workflowId);
        } else {
            WORKFLOW_ID_CONTEXT.remove();
        }
    }

    public static void clearWorkflowIdContext() {
        WORKFLOW_ID_CONTEXT.remove();
    }

    @Transactional(readOnly = true)
    public Map<String, WorkflowTaskCheckpoint> loadCheckpointsByTaskKey(Long executionId) {
        Map<String, WorkflowTaskCheckpoint> map = new LinkedHashMap<>();
        if (executionId == null) {
            return map;
        }
        List<WorkflowTaskCheckpoint> rows = repository.findByExecutionId(executionId);
        if (rows != null) {
            for (WorkflowTaskCheckpoint row : rows) {
                if (row.getTaskKey() != null) {
                    map.put(row.getTaskKey(), row);
                }
            }
        }
        return map;
    }

    @Transactional
    public void resetCheckpointsForFreshRun(Long executionId, Long newGeneration) {
        if (executionId == null) {
            return;
        }
        List<WorkflowTaskCheckpoint> existing = repository.findByExecutionId(executionId);
        if (existing == null || existing.isEmpty()) {
            return;
        }
        long gen = newGeneration != null ? newGeneration : 1L;
        for (WorkflowTaskCheckpoint cp : existing) {
            if (cp.getExecutionGeneration() != null && cp.getExecutionGeneration() > gen) {
                throw new StaleWorkerExecutionException(
                        "Cannot reset checkpoints for execution " + executionId + " with stale generation " + gen
                );
            }
        }
        repository.deleteByExecutionId(executionId);
    }

    public boolean markTaskRunning(
            Long workflowId,
            String taskKey,
            String taskName,
            String taskType,
            Integer executionOrder,
            String dependsOnJson,
            Long generation,
            String workerId,
            int attempt
    ) {
        return markTaskRunning(workflowId, taskKey, taskName, taskType, executionOrder,
                dependsOnJson, generation, workerId, attempt, null);
    }

    public boolean markTaskRunning(
            Long workflowId,
            String taskKey,
            String taskName,
            String taskType,
            Integer executionOrder,
            String dependsOnJson,
            Long generation,
            String workerId,
            int attempt,
            ExecutionOutboxSpec outboxSpec
    ) {
        long startNs = System.nanoTime();
        try {
            return executeWithInsertRaceRetry(workflowId, taskKey, () -> {
                boolean transitioned = doMarkTaskRunning(workflowId, taskKey, taskName, taskType, executionOrder,
                        dependsOnJson, generation, workerId, attempt);
                if (transitioned && outboxSpec != null && isOutboxConfigured()) {
                    outboxWriter.enqueue(outboxSpec);
                }
                return transitioned;
            });
        } finally {
            recordLatency(startNs);
        }
    }

    private boolean doMarkTaskRunning(
            Long workflowId,
            String taskKey,
            String taskName,
            String taskType,
            Integer executionOrder,
            String dependsOnJson,
            Long generation,
            String workerId,
            int attempt
    ) {
        long effectiveGen = generation != null ? generation : 1L;
        Instant now = Instant.now();
        Optional<WorkflowTaskCheckpoint> existingOpt = findForUpdate(workflowId, taskKey);

        if (existingOpt.isPresent()) {
            WorkflowTaskCheckpoint existing = existingOpt.get();
            if (existing.getExecutionGeneration() != null && effectiveGen < existing.getExecutionGeneration()) {
                throw new StaleWorkerExecutionException(
                        "Stale generation " + effectiveGen + " attempted to start task " + taskKey
                                + " (active gen=" + existing.getExecutionGeneration() + ")"
                );
            }
            if (existing.getStatus() == TaskCheckpointStatus.COMPLETED) {
                log.info("Task checkpoint {}/{} already COMPLETED; skipping duplicate run", workflowId, taskKey);
                return false;
            }
            if (existing.getStatus() == TaskCheckpointStatus.SKIPPED) {
                log.info("Task checkpoint {}/{} already SKIPPED (reason={}); refusing transition to RUNNING",
                        workflowId, taskKey, existing.getSkipReason());
                return false;
            }
            if (existing.getStatus() == TaskCheckpointStatus.FAILED) {
                log.info("Task checkpoint {}/{} already FAILED; refusing transition to RUNNING", workflowId, taskKey);
                return false;
            }
            existing.setExecutionGeneration(effectiveGen);
            existing.setWorkerId(workerId);
            existing.setStatus(TaskCheckpointStatus.RUNNING);
            existing.setAttempt(Math.max(1, attempt));
            if (existing.getStartedAt() == null) {
                existing.setStartedAt(now);
            }
            existing.setUpdatedAt(now);
            repository.save(existing);
            return true;
        }

        Long realWorkflowId = WORKFLOW_ID_CONTEXT.get() != null ? WORKFLOW_ID_CONTEXT.get() : workflowId;
        WorkflowTaskCheckpoint created = WorkflowTaskCheckpoint.builder()
                .executionId(workflowId)
                .workflowId(realWorkflowId)
                .taskKey(taskKey)
                .taskName(taskName)
                .taskType(taskType)
                .executionOrder(executionOrder)
                .dependsOnJson(dependsOnJson)
                .status(TaskCheckpointStatus.RUNNING)
                .executionGeneration(effectiveGen)
                .workerId(workerId)
                .attempt(Math.max(1, attempt))
                .startedAt(now)
                .updatedAt(now)
                .build();
        repository.saveAndFlush(created);
        return true;
    }

    private Optional<WorkflowTaskCheckpoint> findForUpdate(Long executionId, String taskKey) {
        Optional<WorkflowTaskCheckpoint> byExec = repository.findByExecutionIdAndTaskKeyForUpdate(executionId, taskKey);
        if (byExec.isPresent()) {
            return byExec;
        }
        Long wfCtx = WORKFLOW_ID_CONTEXT.get();
        if (wfCtx == null || executionId.equals(wfCtx)) {
            return repository.findByWorkflowIdAndTaskKeyForUpdate(executionId, taskKey);
        }
        return Optional.empty();
    }

    @Transactional(readOnly = true)
    public Optional<WorkflowTaskCheckpoint> findCheckpoint(Long workflowId, String taskKey) {
        if (workflowId == null || taskKey == null) {
            return Optional.empty();
        }
        return repository.findByExecutionIdAndTaskKey(workflowId, taskKey);
    }

    public void markTaskTerminal(
            Long workflowId,
            String taskKey,
            String taskName,
            String taskType,
            Integer executionOrder,
            String dependsOnJson,
            TaskCheckpointStatus terminalStatus,
            Long generation,
            String workerId,
            int attempts,
            String outputJson,
            String errorMessage
    ) {
        markTaskTerminal(workflowId, taskKey, taskName, taskType, executionOrder, dependsOnJson,
                terminalStatus, generation, workerId, attempts, outputJson, errorMessage, null);
    }

    public void markTaskTerminal(
            Long workflowId,
            String taskKey,
            String taskName,
            String taskType,
            Integer executionOrder,
            String dependsOnJson,
            TaskCheckpointStatus terminalStatus,
            Long generation,
            String workerId,
            int attempts,
            String outputJson,
            String errorMessage,
            TaskSkipReason skipReason
    ) {
        markTaskTerminal(workflowId, taskKey, taskName, taskType, executionOrder, dependsOnJson,
                terminalStatus, generation, workerId, attempts, outputJson, errorMessage, skipReason, null);
    }

    public boolean markTaskTerminal(
            Long workflowId,
            String taskKey,
            String taskName,
            String taskType,
            Integer executionOrder,
            String dependsOnJson,
            TaskCheckpointStatus terminalStatus,
            Long generation,
            String workerId,
            int attempts,
            String outputJson,
            String errorMessage,
            TaskSkipReason skipReason,
            ExecutionOutboxSpec outboxSpec
    ) {
        long startNs = System.nanoTime();
        try {
            String boundedOutput = enforceOutputBound(outputJson);
            TaskSkipReason effectiveSkipReason = (terminalStatus == TaskCheckpointStatus.SKIPPED)
                    ? (skipReason != null ? skipReason : TaskSkipReason.DEPENDENCY_FAILED)
                    : null;
            return Boolean.TRUE.equals(executeWithInsertRaceRetry(workflowId, taskKey, () -> {
                boolean mutated = doMarkTaskTerminal(workflowId, taskKey, taskName, taskType, executionOrder,
                        dependsOnJson, terminalStatus, generation, workerId, attempts, boundedOutput,
                        errorMessage, effectiveSkipReason);
                if (mutated && outboxSpec != null && isOutboxConfigured()) {
                    outboxWriter.enqueue(outboxSpec);
                }
                return mutated;
            }));
        } finally {
            recordLatency(startNs);
        }
    }

    private boolean doMarkTaskTerminal(
            Long workflowId,
            String taskKey,
            String taskName,
            String taskType,
            Integer executionOrder,
            String dependsOnJson,
            TaskCheckpointStatus terminalStatus,
            Long generation,
            String workerId,
            int attempts,
            String outputJson,
            String errorMessage,
            TaskSkipReason skipReason
    ) {
        long effectiveGen = generation != null ? generation : 1L;
        Instant now = Instant.now();
        String safeError = sanitizeError(errorMessage);
        Optional<WorkflowTaskCheckpoint> existingOpt = findForUpdate(workflowId, taskKey);

        if (existingOpt.isPresent()) {
            WorkflowTaskCheckpoint existing = existingOpt.get();
            if (existing.getExecutionGeneration() != null && effectiveGen < existing.getExecutionGeneration()) {
                throw new StaleWorkerExecutionException(
                        "Stale generation " + effectiveGen + " attempted to mark task " + taskKey
                                + " as " + terminalStatus + " (active gen=" + existing.getExecutionGeneration() + ")"
                );
            }
            if (existing.getStatus() == TaskCheckpointStatus.COMPLETED
                    && terminalStatus != TaskCheckpointStatus.COMPLETED) {
                log.warn("Suppressing regression of COMPLETED checkpoint {}/{} to {}",
                        workflowId, taskKey, terminalStatus);
                return false;
            }
            if (existing.getStatus() == TaskCheckpointStatus.SKIPPED
                    && terminalStatus != TaskCheckpointStatus.SKIPPED) {
                log.warn("Suppressing regression of SKIPPED checkpoint {}/{} to {}",
                        workflowId, taskKey, terminalStatus);
                return false;
            }
            existing.setExecutionGeneration(effectiveGen);
            existing.setWorkerId(workerId);
            existing.setStatus(terminalStatus);
            existing.setSkipReason(skipReason);
            existing.setAttempt(Math.max(existing.getAttempt() != null ? existing.getAttempt() : 0, attempts));
            if (outputJson != null) {
                existing.setOutputJson(outputJson);
            }
            if (safeError != null) {
                existing.setErrorMessage(safeError);
            }
            if (existing.getStartedAt() == null) {
                existing.setStartedAt(now);
            }
            existing.setCompletedAt(now);
            existing.setUpdatedAt(now);
            repository.save(existing);
            return true;
        }

        Long realWorkflowId = WORKFLOW_ID_CONTEXT.get() != null ? WORKFLOW_ID_CONTEXT.get() : workflowId;
        WorkflowTaskCheckpoint created = WorkflowTaskCheckpoint.builder()
                .executionId(workflowId)
                .workflowId(realWorkflowId)
                .taskKey(taskKey)
                .taskName(taskName)
                .taskType(taskType)
                .executionOrder(executionOrder)
                .dependsOnJson(dependsOnJson)
                .status(terminalStatus)
                .skipReason(skipReason)
                .executionGeneration(effectiveGen)
                .workerId(workerId)
                .attempt(attempts)
                .outputJson(outputJson)
                .errorMessage(safeError)
                .startedAt(now)
                .completedAt(now)
                .updatedAt(now)
                .build();
        repository.saveAndFlush(created);
        return true;
    }

    /**
     * Executes a checkpoint mutation in an isolated REQUIRES_NEW transaction (when a
     * PlatformTransactionManager is active) and retries up to MAX_INSERT_RACE_ATTEMPTS
     * on unique-constraint collision (DataIntegrityViolationException), ensuring the retry
     * re-acquires the row via PESSIMISTIC_WRITE and enforces fencing + terminal protection.
     */
    private <T> T executeWithInsertRaceRetry(Long workflowId, String taskKey, Supplier<T> action) {
        DataIntegrityViolationException lastEx = null;
        for (int attempt = 1; attempt <= MAX_INSERT_RACE_ATTEMPTS; attempt++) {
            try {
                if (transactionManager != null) {
                    TransactionTemplate tpl = new TransactionTemplate(transactionManager);
                    tpl.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    return tpl.execute(status -> action.get());
                }
                return action.get();
            } catch (DataIntegrityViolationException dive) {
                lastEx = dive;
                log.warn("Concurrent first-insert race on checkpoint {}/{} (attempt {}/{}); retrying with row lock",
                        workflowId, taskKey, attempt, MAX_INSERT_RACE_ATTEMPTS);
            }
        }
        throw lastEx;
    }

    private String enforceOutputBound(String outputJson) {
        if (outputJson == null) {
            return null;
        }
        if (outputJson.getBytes(StandardCharsets.UTF_8).length > MAX_CHECKPOINT_OUTPUT_BYTES) {
            throw new IllegalArgumentException(
                    "Checkpoint output exceeds maximum size of " + MAX_CHECKPOINT_OUTPUT_BYTES + " bytes"
            );
        }
        return outputJson;
    }

    private String sanitizeError(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String redacted = ExecutionObservabilitySanitizer.redactSensitiveText(raw);
        return redacted.length() > 512 ? redacted.substring(0, 512) : redacted;
    }

    private void recordLatency(long startNs) {
        if (executionMetrics != null) {
            executionMetrics.recordCheckpointDurationNanos(System.nanoTime() - startNs);
        }
    }
}
