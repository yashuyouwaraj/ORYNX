package com.orynx.orchestrator.workflow.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.observability.ObservabilitySanitizer;
import com.orynx.orchestrator.common.security.UserContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.Builder;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Step 40: Durable, append-only workflow lifecycle event recorder.
 * Participates in the caller's database transaction so recorded events stay consistent
 * with workflow/task state transitions and never emit phantom events on rollback.
 */
@Service
@Slf4j
public class WorkflowEventRecorder {

    private static final int MAX_MESSAGE_LEN = 512;
    private static final int MAX_METADATA_LEN = 2048;
    private static final Set<String> FORBIDDEN_METADATA_KEYS = Set.of(
            "password", "secret", "token", "jwt", "authorization", "apikey", "api_key",
            "credential", "credentials", "privatekey", "private_key", "outputjson", "payload"
    );

    private final ExecutionEventRepository executionEventRepository;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    @Autowired
    public WorkflowEventRecorder(
            ExecutionEventRepository executionEventRepository,
            @Autowired(required = false) ObjectMapper objectMapper,
            @Autowired(required = false) MeterRegistry meterRegistry
    ) {
        this.executionEventRepository = executionEventRepository;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.meterRegistry = meterRegistry;
    }

    @Transactional
    public ExecutionEvent record(RecordRequest req) {
        if (req == null || req.getWorkflowId() == null) {
            return null;
        }
        String eventId = (req.getEventId() != null && !req.getEventId().isBlank())
                ? req.getEventId().trim()
                : UUID.randomUUID().toString();

        if (executionEventRepository.existsByWorkflowIdAndEventId(req.getWorkflowId(), eventId)) {
            return null;
        }

        String correlationId = firstNonBlank(
                req.getCorrelationId(),
                MDC.get("requestId"),
                MDC.get("correlationId")
        );

        String actorType = normalizeBounded(req.getActorType(), "SYSTEM", 32);
        String actorId = resolveActorId(req.getActorId(), actorType);
        String category = normalizeBounded(req.getEventCategory(), "WORKFLOW", 32);
        String outcome = normalizeBounded(req.getOutcome(), "INFO", 32);
        String eventType = normalizeBounded(req.getEventType(), "WORKFLOW_EVENT", 64);
        String status = firstNonBlank(req.getStatus(), req.getNewState(), eventType);

        ExecutionEvent entity = ExecutionEvent.builder()
                .workflowId(req.getWorkflowId())
                .taskId(req.getTaskId())
                .executionId(req.getExecutionId())
                .taskName(truncate(req.getTaskName(), 255))
                .status(truncate(status, 255))
                .timestamp(req.getTimestamp() != null ? req.getTimestamp() : System.currentTimeMillis())
                .generation(req.getGeneration())
                .eventId(truncate(eventId, 255))
                .eventType(eventType)
                .eventCategory(category)
                .sourceService(normalizeBounded(req.getSourceService(), "orchestrator-service", 64))
                .actorType(actorType)
                .actorId(truncate(actorId, 128))
                .previousState(truncate(req.getPreviousState(), 64))
                .newState(truncate(req.getNewState(), 64))
                .outcome(outcome)
                .correlationId(truncate(correlationId, 128))
                .causationId(truncate(req.getCausationId(), 128))
                .attemptNumber(req.getAttemptNumber())
                .errorCode(truncate(ObservabilitySanitizer.redactSensitiveText(req.getErrorCode()), 64))
                .message(truncate(ObservabilitySanitizer.redactSensitiveText(req.getMessage()), MAX_MESSAGE_LEN))
                .metadataJson(serializeSafeMetadata(req.getMetadata()))
                .schemaVersion(1)
                .build();

        try {
            ExecutionEvent saved = executionEventRepository.save(entity);
            recordMetric(category, outcome);
            return saved;
        } catch (DataIntegrityViolationException dup) {
            // Concurrent duplicate eventId delivery -> idempotent no-op
            log.debug("Suppressed duplicate workflow event (workflowId={}, eventId={})", req.getWorkflowId(), eventId);
            return null;
        } catch (RuntimeException ex) {
            recordFailure("persist");
            throw ex;
        }
    }

    private String resolveActorId(String explicitActorId, String actorType) {
        if (explicitActorId != null && !explicitActorId.isBlank()) {
            return ObservabilitySanitizer.redactSensitiveText(explicitActorId.trim());
        }
        Long uid = UserContext.getUserId();
        if (uid != null && ("USER".equals(actorType) || "ADMIN".equals(actorType))) {
            return actorType.toLowerCase(Locale.ROOT) + ":" + uid;
        }
        return actorType.toLowerCase(Locale.ROOT) + ":orchestrator";
    }

    private String serializeSafeMetadata(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        Map<String, Object> safe = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            String keyLower = entry.getKey().trim().toLowerCase(Locale.ROOT);
            if (FORBIDDEN_METADATA_KEYS.contains(keyLower)
                    || keyLower.contains("secret")
                    || keyLower.contains("token")
                    || keyLower.contains("password")) {
                continue;
            }
            Object val = entry.getValue();
            if (val instanceof String s) {
                safe.put(entry.getKey().trim(), truncate(ObservabilitySanitizer.redactSensitiveText(s), 256));
            } else {
                safe.put(entry.getKey().trim(), val);
            }
        }
        if (safe.isEmpty()) {
            return null;
        }
        try {
            String json = objectMapper.writeValueAsString(safe);
            return truncate(json, MAX_METADATA_LEN);
        } catch (JsonProcessingException ex) {
            return null;
        }
    }

    private void recordMetric(String category, String outcome) {
        if (meterRegistry != null) {
            Counter.builder("orynx.workflow.events.recorded")
                    .tag("category", category.toLowerCase(Locale.ROOT))
                    .tag("outcome", outcome.toLowerCase(Locale.ROOT))
                    .register(meterRegistry)
                    .increment();
        }
    }

    private void recordFailure(String operation) {
        if (meterRegistry != null) {
            Counter.builder("orynx.workflow.events.failures")
                    .tag("operation", operation)
                    .register(meterRegistry)
                    .increment();
        }
    }

    private static String normalizeBounded(String value, String fallback, int maxLen) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return truncate(value.trim().toUpperCase(Locale.ROOT), maxLen);
    }

    private static String firstNonBlank(String... candidates) {
        if (candidates == null) {
            return null;
        }
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return null;
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return null;
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    @Getter
    @Builder
    public static class RecordRequest {
        private final Long workflowId;
        private final Long taskId;
        private final Long executionId;
        private final String taskName;
        private final String status;
        private final Long timestamp;
        private final Long generation;
        private final String eventId;
        private final String eventType;
        private final String eventCategory;
        private final String sourceService;
        private final String actorType;
        private final String actorId;
        private final String previousState;
        private final String newState;
        private final String outcome;
        private final String correlationId;
        private final String causationId;
        private final Integer attemptNumber;
        private final String errorCode;
        private final String message;
        private final Map<String, Object> metadata;
    }
}
