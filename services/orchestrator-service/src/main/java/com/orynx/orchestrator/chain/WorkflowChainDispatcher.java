package com.orynx.orchestrator.chain;

import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Enqueues and dispatches durable workflow-to-workflow chain triggers.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WorkflowChainDispatcher {

    private final WorkflowRepository workflowRepository;
    private final WorkflowChainStore chainStore;
    private final WorkflowService workflowService;

    @Autowired(required = false)
    private WorkflowEventRecorder workflowEventRecorder;

    @Value("${orynx.chain.max-depth:5}")
    private int maxChainDepth = 5;

    @Value("${orynx.chain.batch-size:20}")
    private int batchSize = 20;

    @Value("${orynx.chain.lease-seconds:30}")
    private long leaseSeconds = 30L;

    @Value("${orynx.chain.max-attempts:5}")
    private int maxAttempts = 5;

    @Value("${orynx.chain.base-backoff-ms:2000}")
    private long baseBackoffMs = 2_000L;

    @Value("${orynx.chain.max-backoff-ms:60000}")
    private long maxBackoffMs = 60_000L;

    private final String defaultWorkerId = "chain-worker-" + UUID.randomUUID().toString().substring(0, 8);

    public void setWorkflowEventRecorder(WorkflowEventRecorder workflowEventRecorder) {
        this.workflowEventRecorder = workflowEventRecorder;
    }

    /**
     * Atomically enqueues durable chain-dispatch rows inside the parent completion transaction.
     */
    public int enqueueForCompletedParent(Workflow parentWorkflow, WorkflowExecution parentExecution) {
        if (parentWorkflow == null || parentWorkflow.getId() == null || parentWorkflow.getUserId() == null) {
            return 0;
        }
        if (parentExecution == null || parentExecution.getId() == null) {
            return 0;
        }

        List<Workflow> children = workflowRepository
                .findByDependsOnWorkflowIdAndAutoTriggerOnDependencyTrue(parentWorkflow.getId());
        if (children == null || children.isEmpty()) {
            return 0;
        }

        int parentDepth = parentExecution.getChainDepth() != null ? parentExecution.getChainDepth() : 0;
        int nextDepth = parentDepth + 1;
        long completedAt = parentExecution.getCompletedAt() != null
                ? parentExecution.getCompletedAt()
                : System.currentTimeMillis();

        int enqueued = 0;
        for (Workflow child : children) {
            if (child == null || child.getId() == null) {
                continue;
            }
            String idempotencyKey = buildIdempotencyKey(parentExecution.getId(), child.getId());

            if (!Objects.equals(child.getUserId(), parentWorkflow.getUserId())) {
                int inserted = chainStore.enqueue(
                        parentWorkflow.getId(),
                        parentExecution.getId(),
                        child.getId(),
                        parentWorkflow.getUserId(),
                        idempotencyKey,
                        parentExecution.getVersionNumber(),
                        completedAt,
                        nextDepth,
                        WorkflowChainDispatchStatus.SKIPPED,
                        maxAttempts,
                        "Cross-owner dependency rejected"
                );
                if (inserted > 0) {
                    recordChainAudit(
                            parentWorkflow.getId(),
                            parentExecution.getId(),
                            "WORKFLOW_CHAIN_SKIPPED",
                            "WARNING",
                            "SKIPPED",
                            "Skipped auto-trigger for child workflow " + child.getId() + ": cross-owner dependency"
                    );
                }
                continue;
            }

            if (nextDepth > maxChainDepth) {
                int inserted = chainStore.enqueue(
                        parentWorkflow.getId(),
                        parentExecution.getId(),
                        child.getId(),
                        parentWorkflow.getUserId(),
                        idempotencyKey,
                        parentExecution.getVersionNumber(),
                        completedAt,
                        nextDepth,
                        WorkflowChainDispatchStatus.SKIPPED,
                        maxAttempts,
                        "Chain depth limit exceeded (max=" + maxChainDepth + ")"
                );
                if (inserted > 0) {
                    recordChainAudit(
                            parentWorkflow.getId(),
                            parentExecution.getId(),
                            "WORKFLOW_CHAIN_SKIPPED",
                            "WARNING",
                            "SKIPPED",
                            "Skipped auto-trigger for child workflow " + child.getId()
                                    + ": chain depth " + nextDepth + " exceeds max " + maxChainDepth
                    );
                }
                continue;
            }

            int inserted = chainStore.enqueue(
                    parentWorkflow.getId(),
                    parentExecution.getId(),
                    child.getId(),
                    parentWorkflow.getUserId(),
                    idempotencyKey,
                    parentExecution.getVersionNumber(),
                    completedAt,
                    nextDepth,
                    WorkflowChainDispatchStatus.PENDING,
                    maxAttempts,
                    null
            );
            if (inserted > 0) {
                enqueued++;
            }
        }
        return enqueued;
    }

    public int pollAndDispatchOnce() {
        return pollAndDispatchOnce(defaultWorkerId);
    }

    public int pollAndDispatchOnce(String workerId) {
        List<WorkflowChainDispatch> claimed = chainStore.claimBatch(workerId, batchSize, leaseSeconds);
        int dispatchedCount = 0;
        for (WorkflowChainDispatch dispatch : claimed) {
            if (processSingleDispatch(dispatch, workerId)) {
                dispatchedCount++;
            }
        }
        return dispatchedCount;
    }

    private boolean processSingleDispatch(WorkflowChainDispatch dispatch, String workerId) {
        try {
            Workflow child = workflowRepository.findById(dispatch.childWorkflowId()).orElse(null);
            if (child == null) {
                chainStore.markSkipped(dispatch.id(), workerId, "Child workflow not found");
                return false;
            }
            if (!Objects.equals(child.getUserId(), dispatch.userId())
                    || !Boolean.TRUE.equals(child.getAutoTriggerOnDependency())
                    || child.getDependsOnWorkflow() == null
                    || !Objects.equals(child.getDependsOnWorkflow().getId(), dispatch.parentWorkflowId())) {
                chainStore.markSkipped(dispatch.id(), workerId, "Child workflow trigger configuration changed");
                return false;
            }
            if (dispatch.chainDepth() > maxChainDepth) {
                chainStore.markSkipped(dispatch.id(), workerId, "Chain depth limit exceeded (max=" + maxChainDepth + ")");
                return false;
            }

            StartWorkflowExecutionRequest req = new StartWorkflowExecutionRequest();
            req.setVersionNumber(null); // Always use child's latest version
            Map<String, Object> triggerMeta = new LinkedHashMap<>();
            triggerMeta.put("source", "WORKFLOW_CHAIN");
            triggerMeta.put("parentWorkflowId", dispatch.parentWorkflowId());
            triggerMeta.put("parentExecutionId", dispatch.parentExecutionId());
            triggerMeta.put("parentVersionNumber", dispatch.parentVersionNumber() != null ? dispatch.parentVersionNumber() : 1);
            triggerMeta.put("completedAt", dispatch.parentCompletedAt());
            req.setInput(Map.of("_trigger", triggerMeta));

            WorkflowExecutionResponse childExec = workflowService.startChainedExecution(
                    dispatch.childWorkflowId(),
                    req,
                    dispatch.userId(),
                    dispatch.idempotencyKey(),
                    dispatch.parentExecutionId(),
                    dispatch.chainDepth()
            );

            chainStore.markDispatched(dispatch.id(), workerId, childExec.getId());
            recordChainAudit(
                    dispatch.childWorkflowId(),
                    childExec.getId(),
                    "WORKFLOW_CHAIN_DISPATCHED",
                    "INFO",
                    "SUCCESS",
                    "Triggered by parent workflow " + dispatch.parentWorkflowId()
                            + " execution #" + dispatch.parentExecutionId()
                            + " (depth=" + dispatch.chainDepth() + ")"
            );
            return true;
        } catch (WorkflowNotFoundException | IllegalArgumentException ex) {
            int nextAttempt = dispatch.attemptCount() + 1;
            chainStore.markFailed(dispatch.id(), workerId, nextAttempt, ex.getMessage());
            recordChainAudit(
                    dispatch.parentWorkflowId(),
                    dispatch.parentExecutionId(),
                    "WORKFLOW_CHAIN_DISPATCH_FAILED",
                    "ERROR",
                    "FAILURE",
                    "Permanent chain dispatch failure for child workflow " + dispatch.childWorkflowId()
                            + ": " + ex.getMessage()
            );
            log.warn("Permanent chain dispatch failure: dispatchId={}, childWorkflowId={}, reason={}",
                    dispatch.id(), dispatch.childWorkflowId(), ex.getMessage());
            return false;
        } catch (RuntimeException ex) {
            int nextAttempt = dispatch.attemptCount() + 1;
            if (nextAttempt >= dispatch.maxAttempts()) {
                chainStore.markFailed(dispatch.id(), workerId, nextAttempt, ex.getMessage());
                recordChainAudit(
                        dispatch.parentWorkflowId(),
                        dispatch.parentExecutionId(),
                        "WORKFLOW_CHAIN_DISPATCH_FAILED",
                        "ERROR",
                        "FAILURE",
                        "Chain dispatch exhausted retries for child workflow " + dispatch.childWorkflowId()
                                + ": " + ex.getMessage()
                );
                log.error("Chain dispatch exhausted retries: dispatchId={}, childWorkflowId={}, attempts={}, reason={}",
                        dispatch.id(), dispatch.childWorkflowId(), nextAttempt, ex.getMessage());
            } else {
                long delayMs = computeBackoffMs(nextAttempt);
                Instant nextAttemptAt = Instant.now().plusMillis(delayMs);
                chainStore.markRetryWait(dispatch.id(), workerId, nextAttempt, nextAttemptAt, ex.getMessage());
                recordChainAudit(
                        dispatch.parentWorkflowId(),
                        dispatch.parentExecutionId(),
                        "WORKFLOW_CHAIN_RETRY_SCHEDULED",
                        "WARNING",
                        "RETRY_WAIT",
                        "Scheduled retry #" + nextAttempt + " for child workflow " + dispatch.childWorkflowId()
                                + ": " + ex.getMessage()
                );
                log.warn("Transient chain dispatch failure (retry scheduled): dispatchId={}, childWorkflowId={}, attempt={}, delayMs={}",
                        dispatch.id(), dispatch.childWorkflowId(), nextAttempt, delayMs);
            }
            return false;
        }
    }

    long computeBackoffMs(int failedAttempt) {
        int exponent = Math.max(0, Math.min(failedAttempt - 1, 10));
        long scaled = baseBackoffMs * (1L << exponent);
        if (scaled < 0L || scaled > maxBackoffMs) {
            return maxBackoffMs;
        }
        return scaled;
    }

    public static String buildIdempotencyKey(long parentExecutionId, long childWorkflowId) {
        return "wf-chain:" + parentExecutionId + ":" + childWorkflowId;
    }

    private void recordChainAudit(
            Long workflowId,
            Long executionId,
            String eventType,
            String status,
            String outcome,
            String message
    ) {
        if (workflowEventRecorder == null || workflowId == null) {
            return;
        }
        try {
            workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                    .workflowId(workflowId)
                    .executionId(executionId)
                    .eventId("chain-" + UUID.randomUUID())
                    .eventType(eventType)
                    .eventCategory("WORKFLOW_CHAIN")
                    .sourceService("orchestrator-service")
                    .actorType("SYSTEM")
                    .status(status)
                    .outcome(outcome)
                    .message(message)
                    .build());
        } catch (Exception ex) {
            log.warn("Failed to record chain audit event {}: {}", eventType, ex.getMessage());
        }
    }
}
