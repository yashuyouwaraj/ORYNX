package com.orynx.realtime.messaging;

import com.orynx.realtime.event.AgentMessageEvent;
import com.orynx.realtime.event.AgentMessagePayload;
import com.orynx.realtime.event.RealtimeDispatchEnvelope;
import com.orynx.realtime.event.TaskExecutionEvent;
import com.orynx.realtime.event.WorkflowRealtimeEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Consumes workflow, task, and agent-handoff Kafka topics using realtime-service's
 * independent consumer group and fans them out to tenant-scoped STOMP destinations.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class RealtimeKafkaConsumer {

    public static final String WORKFLOW_EVENTS_TOPIC = "workflow-events";
    public static final String TASK_EXECUTION_EVENTS_TOPIC = "task-execution-events";
    public static final String AGENT_MESSAGES_TOPIC = AgentMessageEvent.TOPIC;

    private final RealtimeFanoutService fanoutService;

    @KafkaListener(
            topics = WORKFLOW_EVENTS_TOPIC,
            groupId = "${spring.kafka.consumer.group-id:realtime-service}",
            properties = {
                    "spring.json.value.default.type=com.orynx.realtime.event.WorkflowRealtimeEvent",
                    "spring.json.use.type.headers=false"
            }
    )
    public void consumeWorkflowEvent(WorkflowRealtimeEvent event) {
        if (event == null || event.getWorkflowId() == null) {
            log.warn("Ignoring null or malformed WorkflowRealtimeEvent (missing workflowId)");
            return;
        }
        if (event.getTimestamp() == null) {
            event.setTimestamp(System.currentTimeMillis());
        }
        if (event.getEventId() == null || event.getEventId().isBlank()) {
            event.setEventId(UUID.randomUUID().toString());
        }

        fanoutService.dispatch(RealtimeDispatchEnvelope.builder()
                .topicDestination("/topic/workflows/" + event.getWorkflowId())
                .userId(event.getUserId())
                .userQueueDestination(event.getUserId() != null ? "/queue/workflows" : null)
                .payload(event)
                .build());
    }

    @KafkaListener(
            topics = TASK_EXECUTION_EVENTS_TOPIC,
            groupId = "${spring.kafka.consumer.group-id:realtime-service}",
            properties = {
                    "spring.json.value.default.type=com.orynx.realtime.event.TaskExecutionEvent",
                    "spring.json.use.type.headers=false"
            }
    )
    public void consumeTaskEvent(TaskExecutionEvent event) {
        if (event == null || event.getWorkflowId() == null || event.getStatus() == null
                || (event.getTaskId() == null && (event.getTaskName() == null || event.getTaskName().isBlank()))) {
            log.warn("Ignoring null or malformed TaskExecutionEvent");
            return;
        }
        if (event.getTimestamp() == null) {
            event.setTimestamp(System.currentTimeMillis());
        }

        fanoutService.dispatch(RealtimeDispatchEnvelope.builder()
                .topicDestination("/topic/workflows/" + event.getWorkflowId() + "/tasks")
                .userId(event.getUserId())
                .userQueueDestination(event.getUserId() != null ? "/queue/tasks" : null)
                .payload(event)
                .build());
    }

    @KafkaListener(
            topics = AGENT_MESSAGES_TOPIC,
            groupId = "${spring.kafka.consumer.group-id:realtime-service}",
            properties = {
                    "spring.json.value.default.type=com.orynx.realtime.event.AgentMessageEvent",
                    "spring.json.use.type.headers=false"
            }
    )
    public void consumeAgentMessage(AgentMessageEvent event) {
        if (event == null || event.getWorkflowId() == null || event.getExecutionId() == null
                || event.getFromAgentKey() == null || event.getFromAgentKey().isBlank()
                || event.getToAgentKey() == null || event.getToAgentKey().isBlank()) {
            log.warn("Ignoring null or malformed AgentMessageEvent");
            return;
        }

        if ((event.getCorrelationId() == null || event.getCorrelationId().isBlank())
                && org.slf4j.MDC.get("correlationId") != null) {
            event.setCorrelationId(org.slf4j.MDC.get("correlationId"));
        }

        AgentMessagePayload sanitizedPayload = AgentMessagePayload.fromEvent(event);

        fanoutService.dispatch(RealtimeDispatchEnvelope.builder()
                .topicDestination("/topic/workflows/" + event.getWorkflowId() + "/agent-messages")
                .userId(event.getUserId())
                .userQueueDestination(event.getUserId() != null ? "/queue/agent-messages" : null)
                .payload(sanitizedPayload)
                .build());
    }
}
