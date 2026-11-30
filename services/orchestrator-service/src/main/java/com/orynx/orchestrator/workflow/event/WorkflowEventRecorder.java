package com.orynx.orchestrator.workflow.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.observability.ObservabilitySanitizer;
import com.orynx.orchestrator.common.observability.TraceContextSupport;
import com.orynx.orchestrator.common.security.UserContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.Builder;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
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
    private static final int MAX_METADATA_DEPTH = 4;
    private static final int MAX_METADATA_COLLECTION_ITEMS = 32;
    private static final Set<String> FORBIDDEN_METADATA_KEYS = Set.of(
            "password", "passwd", "pwd", "secret", "token", "jwt", "authorization",
            "apikey", "api_key", "access_key", "credential", "credentials",
            "privatekey", "private_key", "outputjson", "payload", "cookie", "session",
            "dsn", "jdbc", "connectionstring"
    );

    private final ExecutionEventRepository executionEventRepository;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final JdbcTemplate jdbcTemplate;

    public WorkflowEventRecorder(
            ExecutionEventRepository executionEventRepository,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this(executionEventRepository, objectMapper, meterRegistry, null);
    }

    @Autowired
    public WorkflowEventRecorder(
            ExecutionEventRepository executionEventRepository,
            @Autowired(required = false) ObjectMapper objectMapper,
            @Autowired(required = false) MeterRegistry meterRegistry,
            @Autowired(required = false) JdbcTemplate jdbcTemplate
    ) {
        this.executionEventRepository = executionEventRepository;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.meterRegistry = meterRegistry;
        this.jdbcTemplate = jdbcTemplate;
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

        String correlationId = ObservabilitySanitizer.sanitizeCorrelationId(firstNonBlank(
                req.getCorrelationId(),
                MDC.get("requestId"),
                MDC.get("correlationId")
        ));

        String actorType = normalizeBounded(req.getActorType(), "SYSTEM", 32);
        String actorId = resolveActorId(req.getActorId(), actorType);
        String category = normalizeBounded(req.getEventCategory(), "WORKFLOW", 32);
        String outcome = normalizeBounded(req.getOutcome(), "INFO", 32);
        String eventType = normalizeBounded(req.getEventType(), "WORKFLOW_EVENT", 64);
        String status = firstNonBlank(req.getStatus(), req.getNewState(), eventType);

        String traceId = TraceContextSupport.normalizeTraceId(req.getTraceId());
        if (traceId == null) {
            traceId = TraceContextSupport.resolveActiveTraceId();
        }
        String spanId = TraceContextSupport.normalizeSpanId(req.getSpanId());
        if (spanId == null) {
            spanId = TraceContextSupport.resolveActiveSpanId();
        }

        ExecutionEvent entity = ExecutionEvent.builder()
                .workflowId(req.getWorkflowId())
                .taskId(req.getTaskId())
                .executionId(req.getExecutionId())
                .taskName(truncate(ObservabilitySanitizer.redactSensitiveText(req.getTaskName()), 255))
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
                .causationId(truncate(ObservabilitySanitizer.sanitizeCorrelationId(req.getCausationId()), 128))
                .attemptNumber(req.getAttemptNumber())
                .errorCode(truncate(ObservabilitySanitizer.redactSensitiveText(req.getErrorCode()), 64))
                .message(truncate(ObservabilitySanitizer.redactSensitiveText(req.getMessage()), MAX_MESSAGE_LEN))
                .metadataJson(serializeSafeMetadata(req.getMetadata()))
                .traceId(traceId)
                .spanId(spanId)
                .schemaVersion(1)
                .build();

        try {
            if (jdbcTemplate != null) {
                Long insertedId = insertIdempotentPostgres(entity);
                if (insertedId == null) {
                    log.debug("Suppressed duplicate workflow event via ON CONFLICT (workflowId={}, eventId={})",
                            req.getWorkflowId(), eventId);
                    return null;
                }
                entity.setId(insertedId);
                recordMetric(category, outcome);
                return entity;
            }
            ExecutionEvent saved = executionEventRepository.save(entity);
            recordMetric(category, outcome);
            return saved;
        } catch (DataIntegrityViolationException dup) {
            // Fallback for non-JdbcTemplate callers (e.g., unit tests)
            log.debug("Suppressed duplicate workflow event (workflowId={}, eventId={})", req.getWorkflowId(), eventId);
            return null;
        } catch (RuntimeException ex) {
            recordFailure("persist");
            throw ex;
        }
    }

    /**
     * Inserts into execution_events using PostgreSQL ON CONFLICT DO NOTHING so concurrent
     * duplicate eventId deliveries never abort the caller's SQL transaction (SQLState 25P02).
     */
    private Long insertIdempotentPostgres(ExecutionEvent e) {
        String sql = """
                INSERT INTO execution_events (
                    workflow_id, task_id, execution_id, task_name, status, timestamp, generation,
                    event_id, event_type, event_category, source_service, actor_type, actor_id,
                    previous_state, new_state, outcome, correlation_id, causation_id,
                    attempt_number, error_code, message, metadata_json, trace_id, span_id, schema_version
                ) VALUES (
                    ?, ?, ?, ?, ?, ?, ?,
                    ?, ?, ?, ?, ?, ?,
                    ?, ?, ?, ?, ?,
                    ?, ?, ?, ?, ?, ?, ?
                )
                ON CONFLICT (workflow_id, event_id)
                WHERE workflow_id IS NOT NULL AND event_id IS NOT NULL
                DO NOTHING
                RETURNING id
                """;
        List<Long> ids = jdbcTemplate.query(
                sql,
                ps -> {
                    ps.setObject(1, e.getWorkflowId(), Types.BIGINT);
                    ps.setObject(2, e.getTaskId(), Types.BIGINT);
                    ps.setObject(3, e.getExecutionId(), Types.BIGINT);
                    ps.setString(4, e.getTaskName());
                    ps.setString(5, e.getStatus());
                    ps.setObject(6, e.getTimestamp(), Types.BIGINT);
                    ps.setObject(7, e.getGeneration(), Types.BIGINT);
                    ps.setString(8, e.getEventId());
                    ps.setString(9, e.getEventType());
                    ps.setString(10, e.getEventCategory());
                    ps.setString(11, e.getSourceService());
                    ps.setString(12, e.getActorType());
                    ps.setString(13, e.getActorId());
                    ps.setString(14, e.getPreviousState());
                    ps.setString(15, e.getNewState());
                    ps.setString(16, e.getOutcome());
                    ps.setString(17, e.getCorrelationId());
                    ps.setString(18, e.getCausationId());
                    ps.setObject(19, e.getAttemptNumber(), Types.INTEGER);
                    ps.setString(20, e.getErrorCode());
                    ps.setString(21, e.getMessage());
                    ps.setString(22, e.getMetadataJson());
                    ps.setString(23, e.getTraceId());
                    ps.setString(24, e.getSpanId());
                    ps.setObject(25, e.getSchemaVersion(), Types.INTEGER);
                },
                (rs, rowNum) -> rs.getLong(1)
        );
        return ids.isEmpty() ? null : ids.get(0);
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
        Map<String, Object> safe = sanitizeMap(raw, 0);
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

    private Map<String, Object> sanitizeMap(Map<?, ?> raw, int depth) {
        Map<String, Object> safe = new LinkedHashMap<>();
        if (depth >= MAX_METADATA_DEPTH) {
            return safe;
        }
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            String key = String.valueOf(entry.getKey()).trim();
            if (key.isEmpty() || isForbiddenKey(key)) {
                continue;
            }
            Object sanitizedVal = sanitizeValue(entry.getValue(), depth + 1);
            if (sanitizedVal != null) {
                safe.put(truncate(key, 64), sanitizedVal);
            }
        }
        return safe;
    }

    private Object sanitizeValue(Object val, int depth) {
        if (val == null || depth > MAX_METADATA_DEPTH) {
            return null;
        }
        if (val instanceof String s) {
            return truncate(ObservabilitySanitizer.redactSensitiveText(s), 256);
        }
        if (val instanceof Number || val instanceof Boolean) {
            return val;
        }
        if (val instanceof Map<?, ?> nestedMap) {
            Map<String, Object> cleaned = sanitizeMap(nestedMap, depth);
            return cleaned.isEmpty() ? null : cleaned;
        }
        if (val instanceof Collection<?> collection) {
            List<Object> items = new ArrayList<>();
            int count = 0;
            for (Object item : collection) {
                if (count >= MAX_METADATA_COLLECTION_ITEMS) {
                    break;
                }
                Object cleanedItem = sanitizeValue(item, depth + 1);
                if (cleanedItem != null) {
                    items.add(cleanedItem);
                    count++;
                }
            }
            return items;
        }
        return truncate(ObservabilitySanitizer.redactSensitiveText(String.valueOf(val)), 256);
    }

    private static boolean isForbiddenKey(String key) {
        String keyLower = key.toLowerCase(Locale.ROOT);
        return FORBIDDEN_METADATA_KEYS.contains(keyLower)
                || keyLower.contains("secret")
                || keyLower.contains("token")
                || keyLower.contains("password")
                || keyLower.contains("passwd")
                || keyLower.contains("authorization")
                || keyLower.contains("credential")
                || keyLower.contains("private_key")
                || keyLower.contains("privatekey")
                || keyLower.contains("api_key")
                || keyLower.contains("apikey")
                || keyLower.contains("cookie")
                || keyLower.contains("dsn")
                || keyLower.contains("jdbc");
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
        private final String traceId;
        private final String spanId;
        private final Map<String, Object> metadata;
    }
}
