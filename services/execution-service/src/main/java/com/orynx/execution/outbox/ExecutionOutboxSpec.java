package com.orynx.execution.outbox;

import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.TaskStartedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.execution.kafka.ExecutionEventProducer;

import java.util.UUID;

/**
 * Immutable specification for enqueueing a domain event into execution_outbox_events
 * within the caller's active database transaction.
 */
public record ExecutionOutboxSpec(
        String eventId,
        String aggregateType,
        String aggregateId,
        String eventType,
        String topic,
        String partitionKey,
        Object payload
) {
    public static final String AGGREGATE_TYPE_WORKFLOW_EXECUTION = "WORKFLOW_EXECUTION";

    public static ExecutionOutboxSpec forTaskStarted(TaskStartedEvent event) {
        if (event == null || event.getWorkflowId() == null) {
            throw new IllegalArgumentException("TaskStartedEvent and workflowId must not be null");
        }
        String eventId = ensureEventId(event.getEventId());
        event.setEventId(eventId);
        String aggKey = String.valueOf(event.getExecutionId() != null ? event.getExecutionId() : event.getWorkflowId());
        String partitionKey = String.valueOf(event.getWorkflowId());
        return new ExecutionOutboxSpec(
                eventId,
                AGGREGATE_TYPE_WORKFLOW_EXECUTION,
                aggKey,
                "TaskStartedEvent",
                ExecutionEventProducer.TOPIC_TASK_STARTED,
                partitionKey,
                event
        );
    }

    public static ExecutionOutboxSpec forTaskCompleted(TaskCompletedEvent event) {
        if (event == null || event.getWorkflowId() == null) {
            throw new IllegalArgumentException("TaskCompletedEvent and workflowId must not be null");
        }
        String eventId = ensureEventId(event.getEventId());
        event.setEventId(eventId);
        String aggKey = String.valueOf(event.getExecutionId() != null ? event.getExecutionId() : event.getWorkflowId());
        String partitionKey = String.valueOf(event.getWorkflowId());
        return new ExecutionOutboxSpec(
                eventId,
                AGGREGATE_TYPE_WORKFLOW_EXECUTION,
                aggKey,
                "TaskCompletedEvent",
                ExecutionEventProducer.TOPIC_TASK_COMPLETED,
                partitionKey,
                event
        );
    }

    public static ExecutionOutboxSpec forWorkflowCompleted(WorkflowCompletedEvent event) {
        if (event == null || event.getWorkflowId() == null) {
            throw new IllegalArgumentException("WorkflowCompletedEvent and workflowId must not be null");
        }
        String eventId = ensureEventId(event.getEventId());
        event.setEventId(eventId);
        String aggKey = String.valueOf(event.getExecutionId() != null ? event.getExecutionId() : event.getWorkflowId());
        String partitionKey = String.valueOf(event.getWorkflowId());
        return new ExecutionOutboxSpec(
                eventId,
                AGGREGATE_TYPE_WORKFLOW_EXECUTION,
                aggKey,
                "WorkflowCompletedEvent",
                ExecutionEventProducer.TOPIC_WORKFLOW_COMPLETED,
                partitionKey,
                event
        );
    }

    public static ExecutionOutboxSpec forWorkflowExecutionPaused(WorkflowExecutionPausedEvent event) {
        if (event == null || event.getWorkflowId() == null) {
            throw new IllegalArgumentException("WorkflowExecutionPausedEvent and workflowId must not be null");
        }
        String eventId = ensureEventId(event.getEventId());
        event.setEventId(eventId);
        String aggKey = String.valueOf(event.getExecutionId() != null ? event.getExecutionId() : event.getWorkflowId());
        String partitionKey = String.valueOf(event.getWorkflowId());
        return new ExecutionOutboxSpec(
                eventId,
                AGGREGATE_TYPE_WORKFLOW_EXECUTION,
                aggKey,
                "WorkflowExecutionPausedEvent",
                ExecutionEventProducer.TOPIC_WORKFLOW_EXECUTION_PAUSED,
                partitionKey,
                event
        );
    }

    private static String ensureEventId(String existing) {
        return (existing != null && !existing.isBlank()) ? existing : UUID.randomUUID().toString();
    }
}
