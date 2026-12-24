package com.orynx.orchestrator.agent;

import com.orynx.orchestrator.common.observability.ObservabilitySanitizer;
import com.orynx.orchestrator.common.observability.WorkflowTracingHelper;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.event.ExecutionEvent;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.converter.MessageConversionException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Step 71: Consumes durable {@link AgentMessageEvent} records from the {@code agent-messages}
 * Kafka topic and persists an idempotent, sanitized, tenant-verified {@code AGENT_HANDOFF}
 * entry in {@code execution_events} so agent handoffs appear in the unified execution timeline.
 *
 * <p>Malformed, incomplete, or cross-tenant payloads raise {@link MessageConversionException},
 * which {@code KafkaReliabilityConfig} treats as non-retryable and forwards directly to
 * {@code agent-messages.DLT}.
 */
@Component
@Slf4j
public class AgentMessageEventConsumer {

    public static final String EVENT_TYPE_AGENT_HANDOFF = "AGENT_HANDOFF";
    public static final String EVENT_TYPE_AGENT_DELEGATION = "AGENT_DELEGATION";
    public static final String EVENT_CATEGORY_EXECUTION = "EXECUTION";
    public static final String TIMELINE_EVENT_ID_PREFIX = "agent-handoff:";
    private static final java.util.Set<String> DELEGATION_TYPES = java.util.Set.of(
            "DELEGATE", "ACCEPT", "REJECT", "CONTEXT_HANDOFF", "RESULT_HANDOFF",
            "CLARIFY", "STATUS", "ESCALATE", "CANCEL"
    );
    private static final int MAX_EVENT_ID_LENGTH = 255;

    private final WorkflowRepository workflowRepository;
    private final WorkflowExecutionRepository workflowExecutionRepository;
    private final WorkflowEventRecorder workflowEventRecorder;

    public AgentMessageEventConsumer(
            WorkflowRepository workflowRepository,
            WorkflowExecutionRepository workflowExecutionRepository,
            WorkflowEventRecorder workflowEventRecorder
    ) {
        this.workflowRepository = workflowRepository;
        this.workflowExecutionRepository = workflowExecutionRepository;
        this.workflowEventRecorder = workflowEventRecorder;
    }

    @KafkaListener(
            topics = AgentMessageEvent.TOPIC,
            groupId = "orchestrator-service",
            properties = {
                    "spring.json.value.default.type=com.orynx.orchestrator.agent.AgentMessageEvent",
                    "spring.json.use.type.headers=false"
            }
    )
    @Transactional
    public void consumeAgentMessage(AgentMessageEvent event) {
        validateEvent(event);

        Long workflowId = event.getWorkflowId();
        Long executionId = event.getExecutionId();
        Long userId = event.getUserId();

        // Enforce tenant isolation: workflow must exist and belong to event.userId
        if (workflowRepository.findByIdAndUserId(workflowId, userId).isEmpty()) {
            throw new MessageConversionException(
                    "Rejected AgentMessageEvent: workflowId=" + workflowId + " is not owned by userId=" + userId
            );
        }

        // Enforce execution-to-workflow integrity
        if (workflowExecutionRepository.findByIdAndWorkflowId(executionId, workflowId).isEmpty()) {
            throw new MessageConversionException(
                    "Rejected AgentMessageEvent: executionId=" + executionId + " does not belong to workflowId=" + workflowId
            );
        }

        String fromAgentKey = sanitizeToken(event.getFromAgentKey(), 64);
        String toAgentKey = sanitizeToken(event.getToAgentKey(), 64);
        String sourceTaskKey = sanitizeToken(event.getSourceTaskKey(), 64);
        String targetTaskKey = sanitizeToken(event.getTargetTaskKey(), 64);
        String messageType = normalizeMessageType(event.getMessageType());
        String idempotencyKey = event.getIdempotencyKey().trim();
        String timelineEventId = buildTimelineEventId(idempotencyKey);

        boolean isDelegation = DELEGATION_TYPES.contains(messageType);
        String eventType = isDelegation ? EVENT_TYPE_AGENT_DELEGATION : EVENT_TYPE_AGENT_HANDOFF;

        try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                workflowId, null, event.getGeneration(), eventType, timelineEventId)) {

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("fromAgentKey", fromAgentKey);
            metadata.put("toAgentKey", toAgentKey);
            metadata.put("sourceTaskKey", sourceTaskKey);
            metadata.put("targetTaskKey", targetTaskKey);
            metadata.put("messageType", messageType);
            metadata.put("idempotencyKey", idempotencyKey);
            metadata.put("hasPayload", event.getPayloadJson() != null && !event.getPayloadJson().isBlank());

            String summaryMessage = isDelegation
                    ? String.format("Agent %s (%s) %s to %s (%s)", fromAgentKey, sourceTaskKey, messageType, toAgentKey, targetTaskKey)
                    : String.format("Agent %s (%s) handed off to %s (%s)", fromAgentKey, sourceTaskKey, toAgentKey, targetTaskKey);

            ExecutionEvent recorded = workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                    .workflowId(workflowId)
                    .executionId(executionId)
                    .generation(event.getGeneration())
                    .taskName(sourceTaskKey + " -> " + targetTaskKey)
                    .status(messageType)
                    .timestamp(event.getTimestamp() != null ? event.getTimestamp() : System.currentTimeMillis())
                    .eventId(timelineEventId)
                    .eventType(eventType)
                    .eventCategory(EVENT_CATEGORY_EXECUTION)
                    .sourceService("orchestrator-service")
                    .actorType("AGENT")
                    .actorId("agent:" + fromAgentKey)
                    .previousState(fromAgentKey)
                    .newState(toAgentKey)
                    .outcome("REJECT".equals(messageType) || "ESCALATE".equals(messageType) ? "WARNING" : "INFO")
                    .correlationId(event.getCorrelationId())
                    .causationId(event.getEventId())
                    .message(summaryMessage)
                    .metadata(metadata)
                    .build());

            if (recorded == null) {
                log.debug("Suppressed duplicate AGENT_HANDOFF timeline event (workflowId={}, executionId={}, idempotencyKey={})",
                        workflowId, executionId, idempotencyKey);
            } else {
                log.info("Recorded AGENT_HANDOFF timeline event id={} (workflowId={}, executionId={}, {} -> {})",
                        recorded.getId(), workflowId, executionId, fromAgentKey, toAgentKey);
            }
        }
    }

    public static String buildTimelineEventId(String idempotencyKey) {
        String trimmed = idempotencyKey.trim();
        String candidate = TIMELINE_EVENT_ID_PREFIX + trimmed;
        if (candidate.length() <= MAX_EVENT_ID_LENGTH) {
            return candidate;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(trimmed.getBytes(StandardCharsets.UTF_8));
            return TIMELINE_EVENT_ID_PREFIX + "sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static void validateEvent(AgentMessageEvent event) {
        if (event == null) {
            throw new MessageConversionException("AgentMessageEvent payload must not be null");
        }
        if (event.getWorkflowId() == null || event.getWorkflowId() <= 0) {
            throw new MessageConversionException("AgentMessageEvent requires a positive workflowId");
        }
        if (event.getExecutionId() == null || event.getExecutionId() <= 0) {
            throw new MessageConversionException("AgentMessageEvent requires a positive executionId");
        }
        if (event.getUserId() == null || event.getUserId() <= 0) {
            throw new MessageConversionException("AgentMessageEvent requires a positive userId");
        }
        if (isBlank(event.getFromAgentKey()) || isBlank(event.getToAgentKey())) {
            throw new MessageConversionException("AgentMessageEvent requires non-blank fromAgentKey and toAgentKey");
        }
        if (isBlank(event.getSourceTaskKey()) || isBlank(event.getTargetTaskKey())) {
            throw new MessageConversionException("AgentMessageEvent requires non-blank sourceTaskKey and targetTaskKey");
        }
        if (isBlank(event.getIdempotencyKey())) {
            throw new MessageConversionException("AgentMessageEvent requires a non-blank idempotencyKey");
        }
    }

    private static String normalizeMessageType(String raw) {
        if (isBlank(raw)) {
            return "HANDOFF";
        }
        String sanitized = sanitizeToken(raw, 32).toUpperCase(Locale.ROOT);
        return sanitized.isEmpty() ? "HANDOFF" : sanitized;
    }

    private static String sanitizeToken(String raw, int maxLen) {
        String redacted = ObservabilitySanitizer.redactSensitiveText(raw.trim());
        if (redacted == null) {
            return "";
        }
        return redacted.length() <= maxLen ? redacted : redacted.substring(0, maxLen);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
