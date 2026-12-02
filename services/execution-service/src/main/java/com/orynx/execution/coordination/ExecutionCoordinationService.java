package com.orynx.execution.coordination;

import com.orynx.execution.event.dto.WorkflowCompletedEvent;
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

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
@Slf4j
public class ExecutionCoordinationService {

    private static final int MAX_CONTROL_UPSERT_ATTEMPTS = 3;

    private final WorkflowExecutionCoordinationRepository repository;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private ExecutionOutboxWriter outboxWriter;

    public boolean isOutboxConfigured() {
        return outboxWriter != null;
    }

    public boolean isOutboxWriteEnabled() {
        return outboxWriter != null && outboxWriter.isWriteEnabled();
    }

    public boolean isOutboxDrainMode() {
        return outboxWriter != null && !outboxWriter.isWriteEnabled();
    }

    public enum RecoveryOutcome {
        RECLAIMED,
        FAILED_EXCEEDED_ATTEMPTS,
        INELIGIBLE
    }

    public record RecoveryResult(RecoveryOutcome outcome, WorkflowExecutionCoordination coordination) {}

    @Transactional
    public ExecutionLeaseAcquisitionResult tryAcquireLease(
            Long workflowId,
            String workflowName,
            String instanceId,
            long leaseDurationSeconds
    ) {
        return tryAcquireLease(workflowId, workflowName, instanceId, leaseDurationSeconds, null);
    }

    @Transactional
    public ExecutionLeaseAcquisitionResult tryAcquireLease(
            Long workflowId,
            String workflowName,
            String instanceId,
            long leaseDurationSeconds,
            String payloadJson
    ) {
        return tryAcquireLease(workflowId, workflowName, instanceId, leaseDurationSeconds, payloadJson, false);
    }

    @Transactional
    public ExecutionLeaseAcquisitionResult tryAcquireLease(
            Long workflowId,
            String workflowName,
            String instanceId,
            long leaseDurationSeconds,
            String payloadJson,
            boolean isResumeRequest
    ) {
        return tryAcquireLease(
                workflowId,
                workflowName,
                instanceId,
                leaseDurationSeconds,
                payloadJson,
                isResumeRequest,
                null
        );
    }

    @Transactional
    public ExecutionLeaseAcquisitionResult tryAcquireLease(
            Long workflowId,
            String workflowName,
            String instanceId,
            long leaseDurationSeconds,
            String payloadJson,
            boolean isResumeRequest,
            Long requestedGeneration
    ) {
        return tryAcquireLease(
                workflowId,
                workflowName,
                instanceId,
                leaseDurationSeconds,
                payloadJson,
                isResumeRequest,
                requestedGeneration,
                null,
                null,
                false
        );
    }

    @Transactional
    public ExecutionLeaseAcquisitionResult tryAcquireLease(
            Long workflowId,
            String workflowName,
            String instanceId,
            long leaseDurationSeconds,
            String payloadJson,
            boolean isResumeRequest,
            Long requestedGeneration,
            Long versionId,
            Integer versionNumber,
            boolean allowTerminalRestart
    ) {
        return tryAcquireLease(
                workflowId,
                workflowId,
                workflowName,
                instanceId,
                leaseDurationSeconds,
                payloadJson,
                null,
                isResumeRequest,
                requestedGeneration,
                versionId,
                versionNumber,
                allowTerminalRestart
        );
    }

    @Transactional
    public ExecutionLeaseAcquisitionResult tryAcquireLease(
            Long executionId,
            Long workflowId,
            String workflowName,
            String instanceId,
            long leaseDurationSeconds,
            String payloadJson,
            String inputJson,
            boolean isResumeRequest,
            Long requestedGeneration,
            Long versionId,
            Integer versionNumber,
            boolean allowTerminalRestart
    ) {
        long coordKey = executionId != null ? executionId : workflowId;
        try {
            return doAcquireLease(
                    coordKey,
                    workflowId,
                    workflowName,
                    instanceId,
                    leaseDurationSeconds,
                    payloadJson,
                    inputJson,
                    isResumeRequest,
                    requestedGeneration,
                    versionId,
                    versionNumber,
                    allowTerminalRestart
            );
        } catch (DataIntegrityViolationException e) {
            log.warn(
                    "Concurrent lease creation race detected for execution {} (workflow {}) on instance {}. Treating as duplicate active lease.",
                    coordKey,
                    workflowId,
                    instanceId
            );
            return repository.findById(coordKey)
                    .map(ExecutionLeaseAcquisitionResult::duplicateActive)
                    .orElseGet(() -> new ExecutionLeaseAcquisitionResult(
                            ExecutionLeaseAcquisitionResult.Status.DUPLICATE_ACTIVE,
                            "Concurrent lease creation race collision",
                            null
                    ));
        }
    }

    private ExecutionLeaseAcquisitionResult doAcquireLease(
            Long coordKey,
            Long workflowId,
            String workflowName,
            String instanceId,
            long leaseDurationSeconds,
            String payloadJson,
            String inputJson,
            boolean isResumeRequest,
            Long requestedGeneration,
            Long versionId,
            Integer versionNumber,
            boolean allowTerminalRestart
    ) {
        Optional<WorkflowExecutionCoordination> existingOpt = findForUpdate(coordKey, workflowId);

        Instant now = Instant.now();
        Instant leaseExpiresAt = now.plusSeconds(leaseDurationSeconds);

        if (existingOpt.isEmpty()) {
            long initialGeneration = (requestedGeneration != null && requestedGeneration > 0L)
                    ? requestedGeneration
                    : 1L;
            WorkflowExecutionCoordination coordination = WorkflowExecutionCoordination.builder()
                    .executionId(coordKey)
                    .workflowId(workflowId)
                    .workflowName(workflowName)
                    .status(ExecutionCoordinationStatus.DISPATCHED)
                    .instanceId(instanceId)
                    .acquiredAt(now)
                    .updatedAt(now)
                    .leaseExpiresAt(leaseExpiresAt)
                    .generation(initialGeneration)
                    .recoveryAttempts(0)
                    .payloadJson(payloadJson)
                    .inputJson(inputJson)
                    .versionId(versionId)
                    .versionNumber(versionNumber)
                    .build();

            WorkflowExecutionCoordination saved = repository.save(coordination);
            log.info("Acquired initial execution lease for execution {} (workflow {}, gen={}, version={}) on instance {}",
                    coordKey, workflowId, initialGeneration, versionNumber, instanceId);
            return ExecutionLeaseAcquisitionResult.acquired(saved);
        }

        WorkflowExecutionCoordination coordination = existingOpt.get();
        ExecutionCoordinationStatus currentStatus = coordination.getStatus();

        long currentGen = coordination.getGeneration() != null ? coordination.getGeneration() : 1L;
        boolean higherAuthoritativeGeneration = requestedGeneration != null && requestedGeneration > currentGen;

        if (currentStatus == ExecutionCoordinationStatus.COMPLETED ||
                currentStatus == ExecutionCoordinationStatus.CANCELLED) {
            if (!(allowTerminalRestart && higherAuthoritativeGeneration)) {
                log.warn(
                        "Workflow {} is already terminal ({}) on instance {}. Rejecting duplicate request.",
                        workflowId,
                        currentStatus,
                        coordination.getInstanceId()
                );
                return ExecutionLeaseAcquisitionResult.duplicateTerminal(coordination);
            }
            log.info(
                    "Workflow {} starting new execution (gen={}, version={}) after prior terminal status {}.",
                    workflowId,
                    requestedGeneration,
                    versionNumber,
                    currentStatus
            );
            coordination.setRecoveryAttempts(0);
            coordination.setLastCompletedExecutionOrder(null);
        }

        long baseNextGen = (coordination.getGeneration() != null ? coordination.getGeneration() : 1L) + 1L;
        long nextGeneration = (requestedGeneration != null && requestedGeneration > baseNextGen)
                ? requestedGeneration
                : baseNextGen;

        if (currentStatus == ExecutionCoordinationStatus.PAUSED) {
            if (!isResumeRequest) {
                log.warn(
                        "Workflow {} is currently PAUSED on instance {}. Rejecting duplicate execution request without resume.",
                        workflowId,
                        coordination.getInstanceId()
                );
                return ExecutionLeaseAcquisitionResult.paused(coordination);
            }
            log.info(
                    "Workflow {} reclaiming lease from PAUSED on instance {} for resumed execution on instance {} (newGen={}).",
                    workflowId,
                    coordination.getInstanceId(),
                    instanceId,
                    nextGeneration
            );
        }

        boolean reclaimedExpiredLease = false;
        if (currentStatus == ExecutionCoordinationStatus.DISPATCHED ||
                currentStatus == ExecutionCoordinationStatus.RUNNING) {
            if (requestedGeneration != null && requestedGeneration < currentGen) {
                log.warn(
                        "Rejecting stale generation {} for active workflow {} (currentGen={}, status={}).",
                        requestedGeneration,
                        workflowId,
                        currentGen,
                        currentStatus
                );
                return ExecutionLeaseAcquisitionResult.duplicateActive(coordination);
            }
            if (!higherAuthoritativeGeneration
                    && coordination.getLeaseExpiresAt() != null
                    && now.isBefore(coordination.getLeaseExpiresAt())) {
                log.warn(
                        "Workflow {} is actively executing on instance {} (status={}, gen={}, leaseExpiresAt={}). Rejecting duplicate execution.",
                        workflowId,
                        coordination.getInstanceId(),
                        currentStatus,
                        coordination.getGeneration(),
                        coordination.getLeaseExpiresAt()
                );
                return ExecutionLeaseAcquisitionResult.duplicateActive(coordination);
            }

            if (higherAuthoritativeGeneration) {
                log.info(
                        "Workflow {} preempting active lease (status={}, oldGen={}) for higher authoritative generation {} (resume={}) on instance {}.",
                        workflowId,
                        currentStatus,
                        currentGen,
                        requestedGeneration,
                        isResumeRequest,
                        instanceId
                );
            } else {
                reclaimedExpiredLease = true;
                log.warn(
                        "Workflow {} execution lease expired on instance {} (status={}, gen={}, leaseExpiresAt={}). Reclaiming lease on instance {} (newGen={}).",
                        workflowId,
                        coordination.getInstanceId(),
                        currentStatus,
                        coordination.getGeneration(),
                        coordination.getLeaseExpiresAt(),
                        instanceId,
                        nextGeneration
                );
            }
        } else if (currentStatus == ExecutionCoordinationStatus.FAILED) {
            log.info(
                    "Workflow {} previously failed on instance {}. Reclaiming lease for re-execution/retry on instance {} (newGen={}).",
                    workflowId,
                    coordination.getInstanceId(),
                    instanceId,
                    nextGeneration
            );
            coordination.setRecoveryAttempts(0);
            coordination.setLastCompletedExecutionOrder(null);
        }

        coordination.setWorkflowName(workflowName);
        coordination.setStatus(ExecutionCoordinationStatus.DISPATCHED);
        coordination.setInstanceId(instanceId);
        coordination.setUpdatedAt(now);
        coordination.setLeaseExpiresAt(leaseExpiresAt);
        coordination.setGeneration(nextGeneration);
        if (versionId != null) {
            coordination.setVersionId(versionId);
        }
        if (versionNumber != null) {
            coordination.setVersionNumber(versionNumber);
        }
        if (payloadJson != null) {
            coordination.setPayloadJson(payloadJson);
        }
        if (inputJson != null) {
            coordination.setInputJson(inputJson);
        }

        WorkflowExecutionCoordination updated = repository.save(coordination);
        return reclaimedExpiredLease
                ? ExecutionLeaseAcquisitionResult.reclaimed(updated)
                : ExecutionLeaseAcquisitionResult.acquired(updated);
    }

    @Transactional
    public void markRunning(Long workflowId, Long generation, String instanceId, long leaseDurationSeconds) {
        Instant now = Instant.now();
        Instant leaseExpiresAt = now.plusSeconds(leaseDurationSeconds);

        int updated = repository.markRunningFenced(workflowId, generation, instanceId, now, leaseExpiresAt);
        if (updated == 0) {
            log.error("Failed to mark workflow {} as RUNNING: worker is fenced (gen={}, instance={})",
                    workflowId, generation, instanceId);
            throw new StaleWorkerExecutionException(
                    "Worker fenced when marking RUNNING for workflow " + workflowId + " (gen=" + generation + ")"
            );
        }
        log.info("Marked workflow {} as RUNNING (gen={}) on instance {}", workflowId, generation, instanceId);
    }

    private Optional<WorkflowExecutionCoordination> findForUpdate(Long coordKey, Long workflowId) {
        Optional<WorkflowExecutionCoordination> byExec = repository.findByExecutionIdForUpdate(coordKey);
        if (byExec.isPresent()) {
            return byExec;
        }
        if (workflowId != null && coordKey.equals(workflowId)) {
            return repository.findByWorkflowIdForUpdate(workflowId);
        }
        return Optional.empty();
    }

    @Transactional
    public void markRunning(Long workflowId, String instanceId, long leaseDurationSeconds) {
        repository.findByWorkflowIdForUpdate(workflowId).ifPresent(c ->
                markRunning(workflowId, c.getGeneration(), instanceId, leaseDurationSeconds)
        );
    }

    @Transactional
    public boolean heartbeat(Long workflowId, Long generation, String instanceId, long leaseDurationSeconds) {
        Instant now = Instant.now();
        Instant newExpiry = now.plusSeconds(leaseDurationSeconds);

        int updated = repository.updateHeartbeat(workflowId, generation, instanceId, now, newExpiry);
        if (updated > 0) {
            log.debug("Heartbeat extended lease for workflow {} (gen={}) on instance {} to {}",
                    workflowId, generation, instanceId, newExpiry);
            return true;
        } else {
            log.warn("Heartbeat rejected for workflow {} (gen={}) on instance {}: lease stolen, fenced, or not RUNNING",
                    workflowId, generation, instanceId);
            return false;
        }
    }

    @Transactional
    public void markCompleted(Long workflowId, Long generation, String instanceId, boolean success) {
        markCompleted(workflowId, generation, instanceId, success, null);
    }

    @Transactional
    public void markCompleted(
            Long workflowId,
            Long generation,
            String instanceId,
            boolean success,
            ExecutionOutboxSpec outboxSpec
    ) {
        ExecutionCoordinationStatus targetStatus = success
                ? ExecutionCoordinationStatus.COMPLETED
                : ExecutionCoordinationStatus.FAILED;

        int updated = repository.markCompletedFenced(
                workflowId,
                generation,
                instanceId,
                targetStatus,
                Instant.now()
        );

        if (updated == 0) {
            log.warn("Fenced worker (gen={}, instance={}) attempted to mark workflow {} as {}",
                    generation, instanceId, workflowId, targetStatus);
            throw new StaleWorkerExecutionException(
                    "Fenced worker cannot mark completion for workflow " + workflowId
            );
        }
        if (outboxSpec != null && isOutboxConfigured()) {
            outboxWriter.enqueue(outboxSpec);
        }
        log.info("Marked workflow {} as {} (gen={}) in coordination record", workflowId, targetStatus, generation);
    }

    @Transactional
    public void markCompleted(Long workflowId, boolean success) {
        markCompleted(workflowId, success, null);
    }

    @Transactional
    public void markCompleted(Long workflowId, boolean success, ExecutionOutboxSpec outboxSpec) {
        repository.findByWorkflowIdForUpdate(workflowId).ifPresent(c -> {
            if (c.getStatus() == ExecutionCoordinationStatus.COMPLETED
                    || c.getStatus() == ExecutionCoordinationStatus.FAILED
                    || c.getStatus() == ExecutionCoordinationStatus.CANCELLED) {
                log.info("Ignoring unfenced markCompleted(success={}) for workflow {} already in terminal state {}",
                        success, workflowId, c.getStatus());
                return;
            }
            Instant now = Instant.now();
            c.setStatus(success ? ExecutionCoordinationStatus.COMPLETED : ExecutionCoordinationStatus.FAILED);
            c.setUpdatedAt(now);
            c.setLeaseExpiresAt(null);
            repository.save(c);
            if (outboxSpec != null && isOutboxConfigured()) {
                outboxWriter.enqueue(outboxSpec);
            }
        });
    }

    @Transactional
    public void markPaused(Long workflowId, Long generation, String instanceId, Integer lastCompletedOrder) {
        markPaused(workflowId, generation, instanceId, lastCompletedOrder, null);
    }

    @Transactional
    public void markPaused(
            Long workflowId,
            Long generation,
            String instanceId,
            Integer lastCompletedOrder,
            ExecutionOutboxSpec outboxSpec
    ) {
        int updated = repository.markPausedFenced(
                workflowId,
                generation,
                instanceId,
                lastCompletedOrder,
                Instant.now()
        );

        if (updated == 0) {
            log.warn("Fenced worker (gen={}, instance={}) attempted to pause workflow {}",
                    generation, instanceId, workflowId);
            throw new StaleWorkerExecutionException(
                    "Fenced worker cannot mark pause for workflow " + workflowId
            );
        }
        if (outboxSpec != null && isOutboxConfigured()) {
            outboxWriter.enqueue(outboxSpec);
        }
        log.info("Marked workflow {} as PAUSED (checkpoint={}, gen={}) in coordination record",
                workflowId, lastCompletedOrder, generation);
    }

    /**
     * Step 33A: Generation-fenced pause with upsert-on-early-control.
     * Accepts pause iff eventGeneration >= coordination.generation (or inserts PAUSED tombstone
     * when pause arrives before initial workflow-execution).
     *
     * @return true if durable coordination state was updated/inserted; false if fenced or terminal.
     */
    public boolean markPausedFenced(
            Long workflowId,
            String workflowName,
            Long eventGeneration,
            Integer lastCompletedOrder
    ) {
        if (workflowId == null || eventGeneration == null || eventGeneration <= 0L) {
            return false;
        }
        return executeWithControlUpsertRetry(workflowId, "PAUSED", () ->
                doMarkPausedFenced(workflowId, workflowName, eventGeneration, lastCompletedOrder));
    }

    private boolean doMarkPausedFenced(
            Long workflowId,
            String workflowName,
            Long eventGeneration,
            Integer lastCompletedOrder
    ) {
        Instant now = Instant.now();
        Optional<WorkflowExecutionCoordination> existingOpt = repository.findByWorkflowIdForUpdate(workflowId);
        if (existingOpt.isEmpty()) {
            WorkflowExecutionCoordination created = WorkflowExecutionCoordination.builder()
                    .workflowId(workflowId)
                    .workflowName(workflowName)
                    .status(ExecutionCoordinationStatus.PAUSED)
                    .lastCompletedExecutionOrder(lastCompletedOrder)
                    .acquiredAt(now)
                    .updatedAt(now)
                    .leaseExpiresAt(null)
                    .generation(eventGeneration)
                    .recoveryAttempts(0)
                    .build();
            repository.saveAndFlush(created);
            log.info("Inserted early PAUSED coordination record for workflow {} (gen={})", workflowId, eventGeneration);
            return true;
        }

        WorkflowExecutionCoordination coordination = existingOpt.get();
        if (coordination.getStatus() == ExecutionCoordinationStatus.CANCELLED
                || coordination.getStatus() == ExecutionCoordinationStatus.COMPLETED
                || coordination.getStatus() == ExecutionCoordinationStatus.FAILED) {
            log.info("Ignoring fenced pause for workflow {} already in terminal state {}",
                    workflowId, coordination.getStatus());
            return false;
        }
        long currentGen = coordination.getGeneration() != null ? coordination.getGeneration() : 1L;
        if (eventGeneration < currentGen) {
            log.warn("Rejecting stale pause for workflow {}: eventGen={} < activeGen={}",
                    workflowId, eventGeneration, currentGen);
            return false;
        }
        coordination.setStatus(ExecutionCoordinationStatus.PAUSED);
        coordination.setGeneration(Math.max(currentGen, eventGeneration));
        if (lastCompletedOrder != null) {
            coordination.setLastCompletedExecutionOrder(lastCompletedOrder);
        }
        coordination.setUpdatedAt(now);
        coordination.setLeaseExpiresAt(null);
        repository.save(coordination);
        log.info("Marked workflow {} as PAUSED (gen={}, checkpoint={}) in coordination record",
                workflowId, coordination.getGeneration(), lastCompletedOrder);
        return true;
    }

    /**
     * Step 33A: Generation-fenced cancellation with upsert-on-early-control.
     * Accepts cancellation iff eventGeneration >= coordination.generation (or inserts CANCELLED tombstone
     * when cancel arrives before initial workflow-execution).
     *
     * @return true if durable coordination state was updated/inserted; false if fenced or terminal.
     */
    public boolean markCancelledFenced(Long workflowId, String workflowName, Long eventGeneration) {
        if (workflowId == null || eventGeneration == null || eventGeneration <= 0L) {
            return false;
        }
        return executeWithControlUpsertRetry(workflowId, "CANCELLED", () ->
                doMarkCancelledFenced(workflowId, workflowName, eventGeneration));
    }

    private boolean doMarkCancelledFenced(Long workflowId, String workflowName, Long eventGeneration) {
        Instant now = Instant.now();
        Optional<WorkflowExecutionCoordination> existingOpt = repository.findByWorkflowIdForUpdate(workflowId);
        if (existingOpt.isEmpty()) {
            WorkflowExecutionCoordination created = WorkflowExecutionCoordination.builder()
                    .workflowId(workflowId)
                    .workflowName(workflowName)
                    .status(ExecutionCoordinationStatus.CANCELLED)
                    .acquiredAt(now)
                    .updatedAt(now)
                    .leaseExpiresAt(null)
                    .generation(eventGeneration)
                    .recoveryAttempts(0)
                    .build();
            repository.saveAndFlush(created);
            log.info("Inserted early CANCELLED coordination record for workflow {} (gen={})", workflowId, eventGeneration);
            return true;
        }

        WorkflowExecutionCoordination coordination = existingOpt.get();
        if (coordination.getStatus() == ExecutionCoordinationStatus.COMPLETED
                || coordination.getStatus() == ExecutionCoordinationStatus.FAILED) {
            log.info("Ignoring fenced cancel for workflow {} already in terminal state {}",
                    workflowId, coordination.getStatus());
            return false;
        }
        long currentGen = coordination.getGeneration() != null ? coordination.getGeneration() : 1L;
        if (eventGeneration < currentGen) {
            log.warn("Rejecting stale cancel for workflow {}: eventGen={} < activeGen={}",
                    workflowId, eventGeneration, currentGen);
            return false;
        }
        coordination.setStatus(ExecutionCoordinationStatus.CANCELLED);
        coordination.setGeneration(Math.max(currentGen, eventGeneration));
        coordination.setUpdatedAt(now);
        coordination.setLeaseExpiresAt(null);
        repository.save(coordination);
        log.info("Marked workflow {} as CANCELLED (gen={}) in coordination record",
                workflowId, coordination.getGeneration());
        return true;
    }

    /**
     * Step 33A: Strict asymmetric generation-fenced resume.
     * Accepts resume ONLY when coordination is PAUSED and eventGeneration > coordination.generation,
     * rejecting stale same-generation resume events arriving after a subsequent pause.
     *
     * @return true if resume was applied; false if fenced, not paused, or absent.
     */
    @Transactional
    public boolean markResumedFenced(Long workflowId, Long eventGeneration) {
        if (workflowId == null || eventGeneration == null || eventGeneration <= 0L) {
            return false;
        }
        Optional<WorkflowExecutionCoordination> existingOpt = repository.findByWorkflowIdForUpdate(workflowId);
        if (existingOpt.isEmpty()) {
            log.info("Ignoring fenced resume for workflow {} (gen={}): no coordination record exists",
                    workflowId, eventGeneration);
            return false;
        }
        WorkflowExecutionCoordination coordination = existingOpt.get();
        if (coordination.getStatus() != ExecutionCoordinationStatus.PAUSED) {
            log.info("Ignoring fenced resume for workflow {} (gen={}): current status is {}",
                    workflowId, eventGeneration, coordination.getStatus());
            return false;
        }
        long currentGen = coordination.getGeneration() != null ? coordination.getGeneration() : 1L;
        if (eventGeneration <= currentGen) {
            log.warn("Rejecting stale/same-generation resume for workflow {}: eventGen={} <= pausedGen={}",
                    workflowId, eventGeneration, currentGen);
            return false;
        }
        coordination.setUpdatedAt(Instant.now());
        coordination.setLeaseExpiresAt(null);
        repository.save(coordination);
        log.info("Acknowledged fenced resume for workflow {} (eventGen={} > pausedGen={})",
                workflowId, eventGeneration, currentGen);
        return true;
    }

    private boolean executeWithControlUpsertRetry(Long workflowId, String signal, Supplier<Boolean> action) {
        DataIntegrityViolationException lastEx = null;
        for (int attempt = 1; attempt <= MAX_CONTROL_UPSERT_ATTEMPTS; attempt++) {
            try {
                if (transactionManager != null) {
                    TransactionTemplate tpl = new TransactionTemplate(transactionManager);
                    tpl.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    return Boolean.TRUE.equals(tpl.execute(status -> action.get()));
                }
                return Boolean.TRUE.equals(action.get());
            } catch (DataIntegrityViolationException dive) {
                lastEx = dive;
                log.warn("Concurrent coordination upsert race for workflow {} signal {} (attempt {}/{}); retrying",
                        workflowId, signal, attempt, MAX_CONTROL_UPSERT_ATTEMPTS);
            }
        }
        throw lastEx;
    }

    @Transactional
    public void markPaused(Long workflowId, Integer lastCompletedOrder) {
        markPaused(workflowId, lastCompletedOrder, null);
    }

    @Transactional
    public void markPaused(Long workflowId, Integer lastCompletedOrder, ExecutionOutboxSpec outboxSpec) {
        repository.findByWorkflowIdForUpdate(workflowId).ifPresent(coordination -> {
            if (coordination.getStatus() == ExecutionCoordinationStatus.CANCELLED
                    || coordination.getStatus() == ExecutionCoordinationStatus.COMPLETED
                    || coordination.getStatus() == ExecutionCoordinationStatus.FAILED) {
                log.info("Ignoring pause signal for workflow {} already in terminal state {}",
                        workflowId, coordination.getStatus());
                return;
            }
            Instant now = Instant.now();
            coordination.setStatus(ExecutionCoordinationStatus.PAUSED);
            if (lastCompletedOrder != null) {
                coordination.setLastCompletedExecutionOrder(lastCompletedOrder);
            }
            coordination.setUpdatedAt(now);
            coordination.setLeaseExpiresAt(null);
            repository.save(coordination);
            if (outboxSpec != null && isOutboxConfigured()) {
                outboxWriter.enqueue(outboxSpec);
            }
            log.info("Marked workflow {} as PAUSED (checkpoint={}) in coordination record",
                    workflowId, lastCompletedOrder);
        });
    }

    @Transactional
    public void markCancelled(Long workflowId) {
        repository.findByWorkflowIdForUpdate(workflowId).ifPresent(coordination -> {
            if (coordination.getStatus() != ExecutionCoordinationStatus.COMPLETED
                    && coordination.getStatus() != ExecutionCoordinationStatus.FAILED) {
                Instant now = Instant.now();
                coordination.setStatus(ExecutionCoordinationStatus.CANCELLED);
                coordination.setUpdatedAt(now);
                coordination.setLeaseExpiresAt(null);
                repository.save(coordination);
                log.info("Marked workflow {} as CANCELLED in coordination record", workflowId);
            }
        });
    }

    @Transactional
    public void markResumed(Long workflowId) {
        repository.findByWorkflowIdForUpdate(workflowId).ifPresent(coordination -> {
            if (coordination.getStatus() == ExecutionCoordinationStatus.PAUSED) {
                Instant now = Instant.now();
                coordination.setUpdatedAt(now);
                coordination.setLeaseExpiresAt(null);
                repository.save(coordination);
                log.info("Acknowledged resume signal for workflow {} while preserving PAUSED coordination state until resume dispatch claims lease (gen={})",
                        workflowId, coordination.getGeneration());
            }
        });
    }

    @Transactional
    public void releaseLeaseOnDispatchFailure(Long workflowId) {
        repository.findByWorkflowIdForUpdate(workflowId).ifPresent(coordination -> {
            if (coordination.getStatus() == ExecutionCoordinationStatus.DISPATCHED) {
                long currentGen = coordination.getGeneration() != null ? coordination.getGeneration() : 1L;
                coordination.setGeneration(Math.max(0L, currentGen - 1L));
                coordination.setLeaseExpiresAt(Instant.EPOCH);
                coordination.setUpdatedAt(Instant.now());
                repository.save(coordination);
                log.info("Released execution lease for workflow {} following dispatch failure while preserving coordination metadata (gen={})",
                        workflowId, coordination.getGeneration());
            }
        });
    }

    @Transactional(readOnly = true)
    public boolean isFenced(Long workflowId, Long generation, String instanceId) {
        if (generation == null || instanceId == null) {
            return false;
        }
        return repository.findById(workflowId)
                .map(c -> !generation.equals(c.getGeneration()) || !instanceId.equals(c.getInstanceId()))
                .orElse(true);
    }

    @Transactional(readOnly = true)
    public boolean isCancelled(Long workflowId) {
        return repository.findById(workflowId)
                .map(c -> c.getStatus() == ExecutionCoordinationStatus.CANCELLED)
                .orElse(false);
    }

    @Transactional(readOnly = true)
    public boolean isPaused(Long workflowId) {
        return repository.findById(workflowId)
                .map(c -> c.getStatus() == ExecutionCoordinationStatus.PAUSED)
                .orElse(false);
    }

    @Transactional(readOnly = true)
    public List<WorkflowExecutionCoordination> findAbandonedExecutions(Instant now) {
        return repository.findAbandonedExecutions(now);
    }

    @Transactional
    public RecoveryResult reclaimForRecovery(
            Long workflowId,
            String recoveryInstanceId,
            long leaseDurationSeconds,
            int maxAttempts
    ) {
        Optional<WorkflowExecutionCoordination> opt = repository.findByWorkflowIdForUpdate(workflowId);
        if (opt.isEmpty()) {
            return new RecoveryResult(RecoveryOutcome.INELIGIBLE, null);
        }

        WorkflowExecutionCoordination c = opt.get();
        Instant now = Instant.now();

        // Must still be abandoned
        if (c.getStatus() != ExecutionCoordinationStatus.DISPATCHED &&
                c.getStatus() != ExecutionCoordinationStatus.RUNNING) {
            return new RecoveryResult(RecoveryOutcome.INELIGIBLE, c);
        }
        if (c.getLeaseExpiresAt() != null && now.isBefore(c.getLeaseExpiresAt())) {
            return new RecoveryResult(RecoveryOutcome.INELIGIBLE, c);
        }

        int attempts = c.getRecoveryAttempts() != null ? c.getRecoveryAttempts() : 0;
        if (attempts >= maxAttempts) {
            log.error("Workflow {} exceeded maximum recovery attempts ({}/{}). Marking FAILED.",
                    workflowId, attempts, maxAttempts);
            c.setStatus(ExecutionCoordinationStatus.FAILED);
            c.setUpdatedAt(now);
            c.setLeaseExpiresAt(null);
            WorkflowExecutionCoordination saved = repository.save(c);
            if (isOutboxConfigured()) {
                Long gen = saved.getGeneration();
                outboxWriter.enqueue(ExecutionOutboxSpec.forWorkflowCompleted(
                        WorkflowCompletedEvent.builder()
                                .workflowId(workflowId)
                                .workflowName(saved.getWorkflowName())
                                .success(false)
                                .generation(gen)
                                .eventId("wf:" + workflowId + ":gen:" + gen + ":workflow-completed")
                                .build()
                ));
            }
            return new RecoveryResult(RecoveryOutcome.FAILED_EXCEEDED_ATTEMPTS, saved);
        }

        long nextGen = (c.getGeneration() != null ? c.getGeneration() : 1L) + 1L;
        c.setGeneration(nextGen);
        c.setRecoveryAttempts(attempts + 1);
        c.setInstanceId(recoveryInstanceId);
        c.setStatus(ExecutionCoordinationStatus.DISPATCHED);
        c.setUpdatedAt(now);
        c.setLeaseExpiresAt(now.plusSeconds(leaseDurationSeconds));

        WorkflowExecutionCoordination saved = repository.save(c);
        log.warn("Recovered abandoned workflow {} on instance {} (gen={}, attempt={}/{})",
                workflowId, recoveryInstanceId, nextGen, attempts + 1, maxAttempts);
        return new RecoveryResult(RecoveryOutcome.RECLAIMED, saved);
    }
}
