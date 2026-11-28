package com.orynx.execution.kafka;

import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.event.dto.WorkflowPausedEvent;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowPauseRegistry;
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
public class WorkflowPauseConsumer {

    private final WorkflowPauseRegistry pauseRegistry;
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
            topics = "workflow-paused",
            groupId = "${orynx.execution.kafka.consumer.group-id:execution-service}",
            concurrency = "${orynx.execution.kafka.consumer.control-concurrency:1}"
    )
    public void consume(WorkflowPausedEvent event, Acknowledgment acknowledgment) {
        if (event != null && event.getWorkflowId() != null) {
            Long workflowId = event.getWorkflowId();
            Long generation = event.getGeneration();

            if (generation == null || generation <= 0L) {
                if (!allowUnversionedLegacy) {
                    log.error("Rejecting unversioned WorkflowPausedEvent for workflow {} (id={}, eventId={}, generation={}): fail-closed fencing active",
                            event.getWorkflowName(), workflowId, event.getEventId(), generation);
                    incrementCounter("orynx.execution.control_events.rejected.unversioned", "pause");
                    if (acknowledgment != null) {
                        acknowledgment.acknowledge();
                    }
                    return;
                }
                log.warn("Accepting legacy unversioned WorkflowPausedEvent for workflow {} (id={}, eventId={}) under compatibility mode",
                        event.getWorkflowName(), workflowId, event.getEventId());
                incrementCounter("orynx.execution.control_events.legacy_accepted", "pause");
                if (coordinationService.isCancelled(workflowId)) {
                    log.info("Ignoring legacy pause request for workflow {} (id={}) because workflow is already CANCELLED.",
                            event.getWorkflowName(), workflowId);
                    if (acknowledgment != null) {
                        acknowledgment.acknowledge();
                    }
                    return;
                }
                coordinationService.markPaused(workflowId, null);
                activeExecutionTracker.pause(workflowId);
                pauseRegistry.pause(workflowId);
            } else {
                log.info("Received fenced pause request for workflow {} (id={}, gen={}, eventId={})",
                        event.getWorkflowName(), workflowId, generation, event.getEventId());
                boolean applied = coordinationService.markPausedFenced(
                        workflowId,
                        event.getWorkflowName(),
                        generation,
                        null
                );
                if (applied) {
                    activeExecutionTracker.pause(workflowId);
                    pauseRegistry.pause(workflowId);
                } else {
                    log.info("Pause signal for workflow {} (id={}, gen={}) was fenced or ignored; skipping in-memory mutation.",
                            event.getWorkflowName(), workflowId, generation);
                    incrementCounter("orynx.execution.control_events.fenced", "pause");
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
