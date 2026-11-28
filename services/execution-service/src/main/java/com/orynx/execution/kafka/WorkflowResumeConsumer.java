package com.orynx.execution.kafka;

import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.event.dto.WorkflowResumedEvent;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class WorkflowResumeConsumer {

    private final WorkflowPauseRegistry pauseRegistry;
    private final ExecutionCoordinationService coordinationService;
    private final ActiveExecutionTracker activeExecutionTracker;

    @Value("${orynx.execution.control-events.allow-unversioned-legacy:false}")
    private boolean allowUnversionedLegacy = false;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    public WorkflowResumeConsumer(WorkflowPauseRegistry pauseRegistry) {
        this(pauseRegistry, null, null);
    }

    @Autowired
    public WorkflowResumeConsumer(
            WorkflowPauseRegistry pauseRegistry,
            ExecutionCoordinationService coordinationService,
            ActiveExecutionTracker activeExecutionTracker
    ) {
        this.pauseRegistry = pauseRegistry;
        this.coordinationService = coordinationService;
        this.activeExecutionTracker = activeExecutionTracker;
    }

    public void setAllowUnversionedLegacy(boolean allowUnversionedLegacy) {
        this.allowUnversionedLegacy = allowUnversionedLegacy;
    }

    @KafkaListener(
            topics = "workflow-resumed",
            groupId = "${orynx.execution.kafka.consumer.group-id:execution-service}",
            concurrency = "${orynx.execution.kafka.consumer.control-concurrency:1}",
            properties = {
                    "spring.json.value.default.type=com.orynx.execution.event.dto.WorkflowResumedEvent",
                    "spring.json.use.type.headers=false"
            }
    )
    public void consumeWorkflowResumed(WorkflowResumedEvent event, Acknowledgment acknowledgment) {
        if (event != null && event.getWorkflowId() != null) {
            Long workflowId = event.getWorkflowId();
            Long generation = event.getGeneration();

            if (generation == null || generation <= 0L) {
                if (!allowUnversionedLegacy) {
                    log.error("Rejecting unversioned WorkflowResumedEvent for workflow {} (id={}, eventId={}, generation={}): fail-closed fencing active",
                            event.getWorkflowName(), workflowId, event.getEventId(), generation);
                    incrementCounter("orynx.execution.control_events.rejected.unversioned", "resume");
                    if (acknowledgment != null) {
                        acknowledgment.acknowledge();
                    }
                    return;
                }
                log.warn("Accepting legacy unversioned WorkflowResumedEvent for workflow {} (id={}, eventId={}) under compatibility mode",
                        event.getWorkflowName(), workflowId, event.getEventId());
                incrementCounter("orynx.execution.control_events.legacy_accepted", "resume");
                if (coordinationService != null) {
                    coordinationService.markResumed(workflowId);
                }
                if (activeExecutionTracker != null) {
                    activeExecutionTracker.clearPause(workflowId);
                }
                pauseRegistry.clear(workflowId);
            } else {
                log.info("Workflow Resumed -> Workflow: {} (id={}, gen={}, eventId={})",
                        event.getWorkflowName(), workflowId, generation, event.getEventId());
                boolean applied = coordinationService == null
                        || coordinationService.markResumedFenced(workflowId, generation);
                if (applied) {
                    if (activeExecutionTracker != null) {
                        activeExecutionTracker.clearPause(workflowId);
                    }
                    pauseRegistry.clear(workflowId);
                    log.info("Pause state cleared for workflow {} (id={}, gen={})",
                            event.getWorkflowName(), workflowId, generation);
                } else {
                    log.info("Resume signal for workflow {} (id={}, gen={}) was fenced or ignored; skipping in-memory mutation.",
                            event.getWorkflowName(), workflowId, generation);
                    incrementCounter("orynx.execution.control_events.fenced", "resume");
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
