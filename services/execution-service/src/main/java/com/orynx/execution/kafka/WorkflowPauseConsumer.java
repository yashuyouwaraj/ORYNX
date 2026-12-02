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
            Long coordKey = event.getExecutionId() != null ? event.getExecutionId() : workflowId;
            Long generation = event.getGeneration();

            if (generation == null || generation <= 0L) {
                if (!allowUnversionedLegacy) {
                    log.error("Rejecting unversioned WorkflowPausedEvent for workflow {} (id={}, exec={}, eventId={}, generation={}): fail-closed fencing active",
                            event.getWorkflowName(), workflowId, coordKey, event.getEventId(), generation);
                    incrementCounter("orynx.execution.control_events.rejected.unversioned", "pause");
                    if (acknowledgment != null) {
                        acknowledgment.acknowledge();
                    }
                    return;
                }
                log.warn("Accepting legacy unversioned WorkflowPausedEvent for workflow {} (id={}, exec={}, eventId={}) under compatibility mode",
                        event.getWorkflowName(), workflowId, coordKey, event.getEventId());
                incrementCounter("orynx.execution.control_events.legacy_accepted", "pause");
                if (coordinationService.isCancelled(coordKey)) {
                    log.info("Ignoring legacy pause request for workflow {} (id={}, exec={}) because execution is already CANCELLED.",
                            event.getWorkflowName(), workflowId, coordKey);
                    if (acknowledgment != null) {
                        acknowledgment.acknowledge();
                    }
                    return;
                }
                coordinationService.markPaused(coordKey, null);
                activeExecutionTracker.pause(coordKey);
                pauseRegistry.pause(coordKey);
            } else {
                log.info("Received fenced pause request for workflow {} (id={}, exec={}, gen={}, eventId={})",
                        event.getWorkflowName(), workflowId, coordKey, generation, event.getEventId());
                boolean applied = coordinationService.markPausedFenced(
                        coordKey,
                        event.getWorkflowName(),
                        generation,
                        null
                );
                if (applied) {
                    activeExecutionTracker.pause(coordKey);
                    pauseRegistry.pause(coordKey);
                } else {
                    log.info("Pause signal for workflow {} (id={}, exec={}, gen={}) was fenced or ignored; skipping in-memory mutation.",
                            event.getWorkflowName(), workflowId, coordKey, generation);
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
