package com.orynx.execution.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.coordination.ExecutionLeaseAcquisitionResult;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.ExecutionService;
import com.orynx.execution.execution.WorkflowExecutionDispatcher;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import com.orynx.execution.observability.ExecutionKafkaTracePropagator;
import com.orynx.execution.observability.ExecutionMetrics;
import com.orynx.execution.observability.ExecutionObservabilitySanitizer;
import com.orynx.execution.outbox.ExecutionOutboxDisabledException;
import com.orynx.execution.worker.ExecutionWorkerProperties;
import com.orynx.execution.worker.WorkerQueueFullException;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class ExecutionRequestConsumer {

    private final ExecutionService executionService;
    private final ExecutionCoordinationService coordinationService;
    private final WorkflowExecutionDispatcher dispatcher;
    private final ExecutionWorkerProperties properties;
    private final ObjectMapper objectMapper;
    private final WorkflowPauseRegistry pauseRegistry;
    private final ActiveExecutionTracker activeExecutionTracker;

    @Autowired(required = false)
    private ExecutionMetrics executionMetrics;

    public ExecutionRequestConsumer(
            ExecutionService executionService,
            ExecutionCoordinationService coordinationService,
            WorkflowExecutionDispatcher dispatcher,
            ExecutionWorkerProperties properties,
            ObjectMapper objectMapper
    ) {
        this(executionService, coordinationService, dispatcher, properties, objectMapper, null, null);
    }

    @Autowired
    public ExecutionRequestConsumer(
            ExecutionService executionService,
            ExecutionCoordinationService coordinationService,
            WorkflowExecutionDispatcher dispatcher,
            ExecutionWorkerProperties properties,
            ObjectMapper objectMapper,
            WorkflowPauseRegistry pauseRegistry,
            ActiveExecutionTracker activeExecutionTracker
    ) {
        this.executionService = executionService;
        this.coordinationService = coordinationService;
        this.dispatcher = dispatcher;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.pauseRegistry = pauseRegistry;
        this.activeExecutionTracker = activeExecutionTracker;
    }

    @KafkaListener(
            topics = "workflow-execution",
            groupId = "${orynx.execution.kafka.consumer.group-id:execution-service}",
            concurrency = "${orynx.execution.kafka.consumer.concurrency:2}",
            autoStartup = "${orynx.execution.outbox.write-enabled:true}"
    )
    public void consume(WorkflowExecutionRequestEvent event, Acknowledgment acknowledgment) {
        if (coordinationService != null && coordinationService.isOutboxDrainMode()) {
            log.warn("Execution outbox is in drain mode (write-enabled=false); refusing workflow-execution intake without acknowledging offset.");
            throw new ExecutionOutboxDisabledException(
                    "Execution outbox is in drain mode (write-enabled=false); refusing new workflow execution intake"
            );
        }
        if (event == null || event.getWorkflowId() == null) {
            log.warn("Received malformed or null WorkflowExecutionRequestEvent. Discarding.");
            if (acknowledgment != null) {
                acknowledgment.acknowledge();
            }
            return;
        }

        Long workflowId = event.getWorkflowId();
        String workflowName = event.getWorkflowName();
        boolean isResume = Boolean.TRUE.equals(event.getResume());

        String prevWorkflowId = MDC.get(ExecutionKafkaTracePropagator.MDC_WORKFLOW_ID);
        String prevExecutionId = MDC.get(ExecutionKafkaTracePropagator.MDC_EXECUTION_ID);
        String prevEventId = MDC.get(ExecutionKafkaTracePropagator.MDC_EVENT_ID);
        String canonicalExecutionId = ExecutionKafkaTracePropagator.resolveCanonicalExecutionId(event, event.getGeneration());
        String safeEventId = ExecutionObservabilitySanitizer.sanitizeCorrelationId(event.getEventId());

        MDC.put(ExecutionKafkaTracePropagator.MDC_WORKFLOW_ID, String.valueOf(workflowId));
        if (canonicalExecutionId != null) {
            MDC.put(ExecutionKafkaTracePropagator.MDC_EXECUTION_ID, canonicalExecutionId);
        }
        if (safeEventId != null) {
            MDC.put(ExecutionKafkaTracePropagator.MDC_EVENT_ID, safeEventId);
        }
        try {
        log.info("========================================");
        log.info("Received Workflow Execution Request (eventId={}, resume={})", event.getEventId(), isResume);
        log.info("Workflow Id   : {}", workflowId);
        log.info("Workflow Name : {}", workflowName);

        if (event.getTasks() != null) {
            log.info("Tasks: count={}", event.getTasks().size());
            event.getTasks().forEach(task ->
                    log.info(
                            "   {}. {} (Retries={})",
                            task.getExecutionOrder(),
                            task.getName(),
                            task.getMaxRetries()
                    )
            );
        }

        String payloadJson = null;
        try {
            payloadJson = objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            log.warn("Could not serialize execution payload for recovery: {}", e.getMessage());
        }

        // Distributed duplicate execution & lease acquisition check
        ExecutionLeaseAcquisitionResult leaseResult;
        if (event.getGeneration() != null) {
            boolean hasVersionOrNewExec = event.getVersionId() != null
                    || event.getVersionNumber() != null
                    || "NEW_EXECUTION".equals(event.getExecutionMode());
            leaseResult = hasVersionOrNewExec
                    ? coordinationService.tryAcquireLease(
                            workflowId,
                            workflowName,
                            dispatcher.getInstanceId(),
                            properties.getLeaseDurationSeconds(),
                            payloadJson,
                            isResume,
                            event.getGeneration(),
                            event.getVersionId(),
                            event.getVersionNumber(),
                            "NEW_EXECUTION".equals(event.getExecutionMode())
                    )
                    : coordinationService.tryAcquireLease(
                            workflowId,
                            workflowName,
                            dispatcher.getInstanceId(),
                            properties.getLeaseDurationSeconds(),
                            payloadJson,
                            isResume,
                            event.getGeneration()
                    );
        } else {
            leaseResult = isResume
                    ? coordinationService.tryAcquireLease(
                            workflowId,
                            workflowName,
                            dispatcher.getInstanceId(),
                            properties.getLeaseDurationSeconds(),
                            payloadJson,
                            true
                    )
                    : coordinationService.tryAcquireLease(
                            workflowId,
                            workflowName,
                            dispatcher.getInstanceId(),
                            properties.getLeaseDurationSeconds(),
                            payloadJson
                    );
        }

        if (!leaseResult.isAcquired()) {
            if (executionMetrics != null) {
                executionMetrics.recordLeaseAcquisition("rejected");
            }
            log.warn(
                    "Execution request for workflow {} (id={}) rejected by coordination guard: {}. Acknowledging to discard duplicate.",
                    workflowName,
                    workflowId,
                    leaseResult.getMessage()
            );
            if (acknowledgment != null) {
                acknowledgment.acknowledge();
            }
            return;
        }

        if (executionMetrics != null) {
            executionMetrics.recordLeaseAcquisition(leaseResult.isReclaimedExpiredLease() ? "reclaimed" : "acquired");
        }

        if (leaseResult.isReclaimedExpiredLease()) {
            String previousMode = event.getExecutionMode();
            event.setExecutionMode("RECOVERY");
            log.warn(
                    "Workflow {} (id={}, gen={}) reclaimed an expired execution lease via Kafka delivery; switching executionMode {} -> RECOVERY to preserve durable checkpoints.",
                    workflowName,
                    workflowId,
                    leaseResult.getGeneration(),
                    previousMode
            );
        }

        if (isResume) {
            if (pauseRegistry != null) {
                pauseRegistry.clear(workflowId);
            }
            if (activeExecutionTracker != null) {
                activeExecutionTracker.clearPause(workflowId);
            }
        }

        try {
            // Dispatch to managed worker pool (non-blocking hand-off) with fencing generation
            executionService.executeWorkflow(event, leaseResult.getGeneration());

            // Acknowledge Kafka message immediately upon safe dispatch into worker queue
            if (acknowledgment != null) {
                acknowledgment.acknowledge();
            }
            log.info("Workflow {} (id={}, gen={}) successfully handed off to worker pool. Kafka offset acknowledged.",
                    workflowName, workflowId, leaseResult.getGeneration());
        } catch (WorkerQueueFullException e) {
            log.error(
                    "Worker pool capacity exhausted for workflow {} (id={}). Releasing lease and backpressuring Kafka.",
                    workflowName,
                    workflowId
            );
            try {
                coordinationService.releaseLeaseOnDispatchFailure(workflowId);
            } catch (Exception ex) {
                log.warn("Failed to release lease on dispatch failure for workflow {}: {}", workflowId, ex.getMessage());
            }
            // Do NOT acknowledge; throw exception so Kafka triggers backpressure and redelivery
            throw e;
        } catch (Exception e) {
            log.error("Failed to dispatch workflow {} (id={}) to worker pool. Releasing lease.", workflowName, workflowId, e);
            try {
                coordinationService.releaseLeaseOnDispatchFailure(workflowId);
            } catch (Exception ex) {
                log.warn("Failed to release lease on dispatch failure for workflow {}: {}", workflowId, ex.getMessage());
            }
            throw e;
        }
        } finally {
            restoreMdc(ExecutionKafkaTracePropagator.MDC_WORKFLOW_ID, prevWorkflowId);
            restoreMdc(ExecutionKafkaTracePropagator.MDC_EXECUTION_ID, prevExecutionId);
            restoreMdc(ExecutionKafkaTracePropagator.MDC_EVENT_ID, prevEventId);
        }
    }

    private static void restoreMdc(String key, String previousValue) {
        if (previousValue == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previousValue);
        }
    }
}
