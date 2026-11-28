package com.orynx.execution.kafka;

import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.event.dto.WorkflowCancelledEvent;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class WorkflowCancellationConsumer {

    private final WorkflowCancellationRegistry registry;
    private final ActiveExecutionTracker activeExecutionTracker;
    private final ExecutionCoordinationService coordinationService;

    @Value("${orynx.execution.control-events.allow-unversioned-legacy:false}")
    private boolean allowUnversionedLegacy = false;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    public void setAllowUnversionedLegacy(boolean allowUnversionedLegacy) {
        this.allowUnversionedLegacy = allowUnversionedLegacy;
    }

    @KafkaListener(
            topics = "workflow-cancelled",
            groupId = "${orynx.execution.kafka.consumer.group-id:execution-service}",
            concurrency = "${orynx.execution.kafka.consumer.control-concurrency:1}"
    )
    public void consume(WorkflowCancelledEvent event, Acknowledgment acknowledgment) {
        if (event != null && event.getWorkflowId() != null) {
            Long workflowId = event.getWorkflowId();
            Long generation = event.getGeneration();

            if (generation == null || generation <= 0L) {
                if (!allowUnversionedLegacy) {
                    log.error("Rejecting unversioned WorkflowCancelledEvent for workflow {} (id={}, eventId={}, generation={}): fail-closed fencing active",
                            event.getWorkflowName(), workflowId, event.getEventId(), generation);
                    incrementCounter("orynx.execution.control_events.rejected.unversioned", "cancel");
                    if (acknowledgment != null) {
                        acknowledgment.acknowledge();
                    }
                    return;
                }
                log.warn("Accepting legacy unversioned WorkflowCancelledEvent for workflow {} (id={}, eventId={}) under compatibility mode",
                        event.getWorkflowName(), workflowId, event.getEventId());
                incrementCounter("orynx.execution.control_events.legacy_accepted", "cancel");
                coordinationService.markCancelled(workflowId);
                activeExecutionTracker.clearPause(workflowId);
                activeExecutionTracker.cancel(workflowId);
                registry.cancel(workflowId);
            } else {
                log.info("Received fenced cancellation for workflow {} (id={}, gen={}, eventId={})",
                        event.getWorkflowName(), workflowId, generation, event.getEventId());
                boolean applied = coordinationService.markCancelledFenced(
                        workflowId,
                        event.getWorkflowName(),
                        generation
                );
                if (applied) {
                    activeExecutionTracker.clearPause(workflowId);
                    activeExecutionTracker.cancel(workflowId);
                    registry.cancel(workflowId);
                } else {
                    log.info("Cancellation signal for workflow {} (id={}, gen={}) was fenced or ignored; skipping in-memory mutation.",
                            event.getWorkflowName(), workflowId, generation);
                    incrementCounter("orynx.execution.control_events.fenced", "cancel");
                }
            }
        }

        if (acknowledgment != null) {
            acknowledgment.acknowledge();
        }
    }

    private void incrementCounter(String name, String eventType) {
        if (meterRegistry != null) {
            meterRegistry.counter(name, "event_type", eventType).increment();
        }
    }
}
