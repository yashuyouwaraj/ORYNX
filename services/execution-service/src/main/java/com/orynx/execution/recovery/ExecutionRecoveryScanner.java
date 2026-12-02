package com.orynx.execution.recovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.coordination.WorkflowExecutionCoordination;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.execution.WorkflowExecutionDispatcher;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.observability.ExecutionMetrics;
import com.orynx.execution.outbox.ExecutionOutboxSpec;
import com.orynx.execution.worker.ExecutionWorkerProperties;
import com.orynx.execution.worker.WorkerQueueFullException;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

@Component
@Slf4j
@RequiredArgsConstructor
@ConditionalOnProperty(name = "orynx.execution.worker.recovery-enabled", havingValue = "true", matchIfMissing = true)
public class ExecutionRecoveryScanner {

    private final ExecutionCoordinationService coordinationService;
    private final WorkflowExecutionDispatcher dispatcher;
    private final ExecutionEventProducer executionEventProducer;
    private final ExecutionWorkerProperties properties;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private ExecutionMetrics executionMetrics;

    @Scheduled(
            fixedDelayString = "${orynx.execution.worker.recovery-interval-seconds:60}000",
            initialDelayString = "${orynx.execution.worker.recovery-initial-delay-seconds:30}000"
    )
    public void scanAndRecoverAbandonedExecutions() {
        try {
            if (coordinationService.isOutboxDrainMode()) {
                log.warn("Execution outbox is in drain mode (write-enabled=false); pausing abandoned execution recovery scan.");
                return;
            }
            Instant now = Instant.now();
            List<WorkflowExecutionCoordination> abandoned = coordinationService.findAbandonedExecutions(now);

            if (abandoned.isEmpty()) {
                return;
            }

            log.warn("Discovered {} abandoned execution(s) with expired leases", abandoned.size());

            for (WorkflowExecutionCoordination c : abandoned) {
                recoverExecution(c);
            }
        } catch (Throwable t) {
            log.error("Unhandled error during abandoned execution recovery scan: {}", t.getMessage(), t);
        }
    }

    public void recoverExecution(WorkflowExecutionCoordination c) {
        Long workflowId = c.getWorkflowId();
        Long execId = c.getExecutionId() != null ? c.getExecutionId() : workflowId;
        String workflowName = c.getWorkflowName();

        ExecutionCoordinationService.RecoveryResult result = coordinationService.reclaimForRecovery(
                execId,
                dispatcher.getInstanceId(),
                properties.getLeaseDurationSeconds(),
                properties.getMaxRecoveryAttempts()
        );

        if (result.outcome() == ExecutionCoordinationService.RecoveryOutcome.FAILED_EXCEEDED_ATTEMPTS) {
            if (executionMetrics != null) {
                executionMetrics.recordRecoveryAttempt("failed_max_attempts");
            }
            log.error("Workflow {} (id={}, exec={}) exceeded maximum recovery attempts. Emitting workflow failure event.",
                    workflowName, workflowId, execId);
            if (!coordinationService.isOutboxConfigured()) {
                Long gen = result.coordination() != null ? result.coordination().getGeneration() : c.getGeneration();
                executionEventProducer.publishWorkflowCompleted(
                        WorkflowCompletedEvent.builder()
                                .workflowId(workflowId)
                                .executionId(c.getExecutionId())
                                .workflowName(workflowName)
                                .success(false)
                                .generation(gen)
                                .eventId("wf:" + workflowId + ":exec:" + execId + ":gen:" + gen + ":workflow-completed")
                                .build()
                );
            }
        } else if (result.outcome() == ExecutionCoordinationService.RecoveryOutcome.RECLAIMED) {
            if (executionMetrics != null) {
                executionMetrics.recordRecoveryAttempt("reclaimed");
            }
            WorkflowExecutionCoordination reclaimed = result.coordination();
            if (reclaimed.getPayloadJson() != null) {
                try {
                    WorkflowExecutionRequestEvent event = objectMapper.readValue(
                            reclaimed.getPayloadJson(),
                            WorkflowExecutionRequestEvent.class
                    );
                    event.setExecutionMode("RECOVERY");
                    log.info("Redispatching recovered workflow {} (id={}, exec={}, gen={}) to worker pool",
                            workflowName, workflowId, execId, reclaimed.getGeneration());
                    dispatcher.dispatch(event, reclaimed.getGeneration());
                } catch (WorkerQueueFullException e) {
                    log.warn("Worker queue saturated during recovery dispatch for workflow {} (exec={}); releasing lease for retry.",
                            workflowId, execId);
                    coordinationService.releaseLeaseOnDispatchFailure(execId);
                } catch (Exception e) {
                    log.error("Failed to deserialize payload for recovered workflow {} (exec={}): {}", workflowId, execId, e.getMessage());
                }
            } else {
                log.warn("Abandoned workflow {} (id={}, exec={}) has no stored payload; cannot auto-redispatch. Marking FAILED.",
                        workflowName, workflowId, execId);
                Long gen = reclaimed.getGeneration();
                WorkflowCompletedEvent completedEvent = WorkflowCompletedEvent.builder()
                        .workflowId(workflowId)
                        .executionId(c.getExecutionId())
                        .workflowName(workflowName)
                        .success(false)
                        .generation(gen)
                        .eventId("wf:" + workflowId + ":exec:" + execId + ":gen:" + gen + ":workflow-completed")
                        .build();
                if (coordinationService.isOutboxConfigured()) {
                    coordinationService.markCompleted(
                            execId,
                            false,
                            ExecutionOutboxSpec.forWorkflowCompleted(completedEvent)
                    );
                } else {
                    coordinationService.markCompleted(execId, false);
                    executionEventProducer.publishWorkflowCompleted(completedEvent);
                }
            }
        } else if (executionMetrics != null) {
            executionMetrics.recordRecoveryAttempt("skipped");
        }
    }
}
