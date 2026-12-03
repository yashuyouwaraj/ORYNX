package com.orynx.realtime.event;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Sanitized outbound STOMP payload for agent handoff streaming (parity with
 * orchestrator-service's {@code AgentMessageResponse}, omitting internal userId).
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AgentMessagePayload {

    public static final int MAX_PAYLOAD_BYTES = 16_384;
    private static final Pattern SECRET_REF_PATTERN = Pattern.compile("\\{\\{\\s*secret\\s*:[^}]*}}", Pattern.CASE_INSENSITIVE);
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._~+/-]+=*");

    private Long workflowId;
    private Long executionId;
    private Long generation;
    private String fromAgentKey;
    private String toAgentKey;
    private String sourceTaskKey;
    private String targetTaskKey;
    private String messageType;
    private String payloadJson;
    private String correlationId;
    private String idempotencyKey;
    private Long createdAt;

    public static AgentMessagePayload fromEvent(AgentMessageEvent event) {
        return AgentMessagePayload.builder()
                .workflowId(event.getWorkflowId())
                .executionId(event.getExecutionId())
                .generation(event.getGeneration())
                .fromAgentKey(sanitizeToken(event.getFromAgentKey(), 64))
                .toAgentKey(sanitizeToken(event.getToAgentKey(), 64))
                .sourceTaskKey(sanitizeToken(event.getSourceTaskKey(), 64))
                .targetTaskKey(sanitizeToken(event.getTargetTaskKey(), 64))
                .messageType(sanitizeToken(event.getMessageType(), 64))
                .payloadJson(sanitizePayloadJson(event.getPayloadJson()))
                .correlationId(sanitizeToken(event.getCorrelationId(), 128))
                .idempotencyKey(sanitizeToken(event.getIdempotencyKey(), 128))
                .createdAt(event.getTimestamp() != null ? event.getTimestamp() : System.currentTimeMillis())
                .build();
    }

    private static String sanitizeToken(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String cleaned = raw.replaceAll("[\\r\\n\\t\\p{Cntrl}]", "").trim();
        if (cleaned.length() > maxLen) {
            return cleaned.substring(0, maxLen);
        }
        return cleaned;
    }

    private static String sanitizePayloadJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String sanitized = SECRET_REF_PATTERN.matcher(raw).replaceAll("[REDACTED_SECRET]");
        sanitized = BEARER_PATTERN.matcher(sanitized).replaceAll("Bearer [REDACTED]");
        if (sanitized.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) {
            return null;
        }
        return sanitized;
    }
}
